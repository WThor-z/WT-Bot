// Run only on a dedicated emulator with both debug APKs installed.
// Default: interrupt the direct TLS stream after commit. --relay: restart a real WSS gateway.
import assert from "node:assert/strict"
import { execFile, spawn, type ChildProcess } from "node:child_process"
import { once } from "node:events"
import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs"
import { createConnection, createServer, type Socket } from "node:net"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { DatabaseSync } from "node:sqlite"
import { setTimeout as sleep } from "node:timers/promises"
import { fileURLToPath } from "node:url"
import { promisify } from "node:util"
import { TestRelay, stop } from "./relay.ts"

const device = process.argv[2]
const remote = process.argv[3] === "--relay"
assert.ok(process.argv.length === 3 || (process.argv.length === 4 && remote))
assert.match(device ?? "", /^emulator-\d+$/, "Specify a dedicated test emulator, e.g. emulator-5554")
const exec = promisify(execFile)
const binary = fileURLToPath(new URL("../../target/release/wtbot-runtime", import.meta.url))
const worker = fileURLToPath(new URL("../dist/index.js", import.meta.url))
assert.ok(existsSync(binary) && existsSync(worker))
const root = mkdtempSync(join(tmpdir(), "wtbot-mobile-"))
const env = { PATH: process.env.PATH, WTBOT_TEST_FAUX: "1" }
let host: ChildProcess | undefined
const gateway = new TestRelay(binary, root)
let forwarded: string | undefined
const cli = async (...args: string[]) =>
  (await exec(binary, ["--data-dir", root, ...args], { env, timeout: 10000 })).stdout.trim()

async function waitForHost(online: boolean) {
  for (let attempt = 0; attempt < 200; attempt++) {
    assert.ok(host && host.exitCode === null && host.signalCode === null, "Desktop stopped")
    if (existsSync(join(root, "runtime.sock"))) {
      const state = JSON.parse(await cli("status"))
      if (!remote || (state.relay?.state === "online") === online) return state
    }
    await sleep(50)
  }
  throw new Error("Desktop did not reach expected relay state")
}

async function startHost(listen: boolean) {
  const args = ["--data-dir", root, "serve", "--worker", worker, "--idle-seconds", "4"]
  if (listen) args.push("--listen", "127.0.0.1:0")
  if (remote) args.push(...gateway.args)
  host = spawn(binary, args, { env, stdio: ["ignore", "ignore", "inherit"] })
  const status = await waitForHost(true)
  assert.equal(Boolean(status.listen), listen)
  assert.equal(status.workerPid, null)
}

async function test(name: string, argument: string, invite: string, upgrade = false, interruptPort = 0) {
  const background = name === "DesktopUiTest" || name === "DesktopReconnectTest"
  const sleepTest = name === "DesktopBackgroundTest"
  if ((background || sleepTest) && Number((await exec("adb", ["-s", device!, "shell", "getprop", "ro.build.version.sdk"])).stdout) >= 33) {
    await exec("adb", ["-s", device!, "shell", "pm", sleepTest ? "revoke" : "grant",
      "dev.wthor.wtbot.debug", "android.permission.POST_NOTIFICATIONS"])
  }
  // Do not surface the invitation in an execFile error or instrumentation report.
  const { stdout } = await exec("adb", ["-s", device!, "shell", "am", "instrument", "-w", "-e", argument, invite,
    "-e", "wtbotBackground", String(background), "-e", "wtbotInterruptPort", String(interruptPort),
    "-e", "wtbotUpgradeRelay", String(upgrade), "-e", "class", "dev.wthor.wtbot." + name,
    "dev.wthor.wtbot.debug.test/androidx.test.runner.AndroidJUnitRunner"],
    { timeout: 120000 }).catch(() => { throw new Error(name + ": adb failed or timed out") })
  assert.match(stdout.replace(/wtbot[12]\.[\w-]+/g, "<redacted>"), /OK \(1 test\)/)
  console.log(name, "passed")
}

// The emulator tells the proxy when it is in the background or foreground.
// Only interrupt this disposable phone's stream. The proxy never decrypts it.
async function testIdleReconnect(code: string) {
  const invite = JSON.parse(Buffer.from(code.split(".")[1]!, "base64url").toString())
  const peers = new Set<Socket>()
  const destination = remote ? gateway.port : invite.port
  let drops = 0
  let dropNext = false
  const control = createServer(signal => {
    drops++
    dropNext = peers.size === 0
    for (const peer of peers) peer.destroy()
    signal.end()
  })
  const proxy = createServer(phone => {
    if (dropNext) {
      dropNext = false
      phone.destroy()
      return
    }
    const upstream = createConnection(destination, "127.0.0.1")
    for (const socket of [phone, upstream]) {
      peers.add(socket)
      socket.on("error", () => socket.destroy())
      socket.on("close", () => {
        peers.delete(socket)
        phone.destroy()
        upstream.destroy()
      })
    }
    phone.pipe(upstream).pipe(phone)
  })
  let reverse: string | undefined
  try {
    control.listen(0, "127.0.0.1")
    await once(control, "listening")
    const interrupt = control.address()
    assert.ok(interrupt && typeof interrupt === "object")
    proxy.listen(0, "127.0.0.1")
    await once(proxy, "listening")
    const addr = proxy.address()
    assert.ok(addr && typeof addr === "object")
    if (remote) {
      const tcp = "tcp:" + addr.port
      await exec("adb", ["-s", device!, "reverse", "--no-rebind", tcp, tcp])
      reverse = tcp
      invite.relay.url = "wss://127.0.0.1:" + addr.port + "/"
    } else invite.port = addr.port
    const prefix = remote ? "wtbot2." : "wtbot1."
    await test("DesktopReconnectTest", "wtbotReconnectInvite",
      prefix + Buffer.from(JSON.stringify(invite)).toString("base64url"), false, interrupt.port)
    assert.equal(drops, 2)
  } finally {
    for (const peer of peers) peer.destroy()
    control.close()
    proxy.close()
    if (reverse) await exec("adb", ["-s", device!, "reverse", "--remove", reverse])
  }
}

async function testLostReceipt() {
  const code = await cli("pair", "--host", "10.0.2.2")
  const invite = JSON.parse(Buffer.from(code.split(".")[1]!, "base64url").toString())
  const db = new DatabaseSync(join(root, "host.sqlite"), { readOnly: true })
  const count = db.prepare("SELECT count(*) AS n FROM works")
  const before = count.get()!.n
  assert.equal(before, 1) // RemoteClientTest wrote one message before the UI test.
  const peers = new Set<Socket>()
  let dropUntil = 0
  let retries = 0
  const relay = createServer(phone => {
    if (Date.now() < dropUntil) {
      retries++
      phone.destroy()
      return
    }
    const upstream = createConnection(invite.port, "127.0.0.1")
    for (const socket of [phone, upstream]) {
      peers.add(socket)
      socket.on("error", () => socket.destroy())
      socket.on("close", () => {
        peers.delete(socket)
        phone.destroy()
        upstream.destroy()
      })
    }
    phone.pipe(upstream)
    upstream.on("data", bytes => {
      // When the database first contains a new durable work, interrupt all connections
      // before forwarding another byte, including any concurrent long-poll notification.
      if (!dropUntil && count.get()!.n !== before) {
        dropUntil = Date.now() + 1600
        for (const peer of peers) peer.destroy()
        return
      }
      if (!phone.write(bytes)) upstream.pause()
    })
    phone.on("drain", () => upstream.resume())
    upstream.on("end", () => phone.end())
  })
  try {
    relay.listen(0, "127.0.0.1")
    await once(relay, "listening")
    const addr = relay.address()
    assert.ok(addr && typeof addr === "object")
    const forwarded = { ...invite, port: addr.port }
    await test("DesktopUiTest", "wtbotUiInvite", "wtbot1." + Buffer.from(JSON.stringify(forwarded)).toString("base64url"))
    assert.ok(dropUntil > 0 && retries > 0, "Expected a lost receipt and at least one failed reconnect")
    // One transport message, one recovered message, one explicitly stopped message.
    const rows = db.prepare("SELECT state, submission_id FROM works ORDER BY position").all()
    assert.deepEqual(rows.map(row => row.state), ["done", "done", "stopped"])
    assert.equal(new Set(rows.map(row => row.submission_id)).size, 3)
    assert.ok(rows.every(row => row.submission_id !== null))
    console.log("Receipt dropped after commit. Three requests, three distinct submissions, no duplicate.")
  } finally {
    for (const socket of peers) socket.destroy()
    relay.close()
    db.close()
  }
}

async function testRelayRestart() {
  const db = new DatabaseSync(join(root, "host.sqlite"), { readOnly: true })
  try {
    const count = db.prepare("SELECT count(*) AS n FROM works")
    assert.equal(count.get()!.n, 1)
    const invite = await cli("pair", "--relay")
    let finished = false
    const ui = test("DesktopUiTest", "wtbotUiInvite", invite).finally(() => { finished = true })
    const restart = async () => {
      while (!finished && count.get()!.n === 1) await sleep(10)
      if (finished) return false
      await stop(gateway.process)
      await waitForHost(false)
      await gateway.start()
      await waitForHost(true)
      return true
    }
    const result = await Promise.allSettled([ui, restart()])
    for (const r of result) if (r.status === "rejected") throw r.reason
    assert.ok(result[1].status === "fulfilled" && result[1].value)
    const rows = db.prepare("SELECT state, submission_id FROM works ORDER BY position").all()
    assert.deepEqual(rows.map(row => row.state), ["done", "done", "stopped"])
    assert.ok(rows.every(row => row.submission_id !== null))
    assert.equal(new Set(rows.map(row => row.submission_id)).size, 3)
    console.log("WSS restarted after commit. Desktop rejoined, no duplicate submissions.")
  } finally {
    db.close()
  }
}

async function idleSample() {
  for (let i = 0; i < 120; i++) {
    const state = await waitForHost(true)
    if (state.workerPid === null && !state.openSessions) {
      for (const [name, proc] of [["relay", gateway.process], ["desktop", host]] as const) {
        const stats = readFileSync("/proc/" + proc!.pid + "/smaps_rollup", "utf8")
        console.log(name, "idle PSS (KiB)", Number(/^Pss:\s+(\d+)/m.exec(stats)?.[1]))
      }
      return
    }
    await sleep(100)
  }
  throw new Error("Worker did not exit after idle timeout")
}

try {
  if (remote) {
    await gateway.start()
    const tcp = "tcp:" + gateway.port
    await exec("adb", ["-s", device!, "reverse", "--no-rebind", tcp, tcp])
    forwarded = tcp
  }
  await startHost(!remote)
  await cli("create", "reader", "--provider", "faux", "--model", "faux-1")
  const route = remote ? ["--relay"] : ["--host", "10.0.2.2"]
  await test("RemoteClientTest", "wtbotInvite", await cli("pair", ...route))
  await testIdleReconnect(await cli("pair", ...route))
  if (remote) await testRelayRestart()
  else await testLostReceipt()
  await test("BotManagementUiTest", "wtbotManageInvite", await cli("pair", ...route, "--manage-bots"))
  await test("DesktopBackgroundTest", "wtbotSleepInvite", await cli("pair", ...route))
  if (remote) {
    await idleSample()
    await stop(host)
    await startHost(true)
    await test("RemoteClientTest", "wtbotInvite", await cli("pair", "--host", "10.0.2.2"), true)
    console.log("Direct pairing upgraded, grant rotated, unavailable LAN fell back to WSS.")
  }
  assert.deepEqual(JSON.parse(await cli("devices")), [])
} finally {
  await Promise.all([stop(host), stop(gateway.process)])
  rmSync(root, { recursive: true, force: true })
  if (forwarded) await exec("adb", ["-s", device!, "reverse", "--remove", forwarded])
}
