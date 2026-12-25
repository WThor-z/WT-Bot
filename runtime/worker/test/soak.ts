// Loopback only. Measure the actual release service and paired TLS API in a disposable directory.
// Usage: node worker/test/soak.ts <duration seconds> [interval seconds] [idle timeout seconds] [--relay]
import assert from "node:assert/strict"
import { execFile, spawn, type ChildProcess } from "node:child_process"
import { randomUUID } from "node:crypto"
import { once } from "node:events"
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { setTimeout as sleep } from "node:timers/promises"
import { fileURLToPath } from "node:url"
import { promisify } from "node:util"
import { TestRelay, stop, pairPhone } from "./relay.ts"

const args = process.argv.slice(2)
const remote = args.at(-1) === "--relay"
if (remote) args.pop()
assert.ok(args.length <= 3)
const [duration = 60, interval = 2, idle = 10] = args.map(Number)
assert.ok([duration, interval, idle].every(n => Number.isSafeInteger(n) && n > 0))
assert.ok(duration <= 7 * 86400 && interval < idle && idle <= 300)
const binary = fileURLToPath(new URL("../../target/release/wtbot-runtime", import.meta.url))
const entry = fileURLToPath(new URL("../dist/index.js", import.meta.url))
assert.ok(existsSync(binary) && existsSync(entry))
const root = mkdtempSync(join(tmpdir(), "wtbot-soak-"))
const env = { PATH: process.env.PATH, WTBOT_TEST_FAUX: "1" }
const exec = promisify(execFile)
const cli = async (...args: string[]) =>
  (await exec(binary, ["--data-dir", root, ...args], { env, timeout: 10000 })).stdout.trim()
const gateway = remote ? new TestRelay(binary, root) : null
let host: ChildProcess
const start = Date.now()
const end = start + duration * 1000
let stopped = false
for (const sig of ["SIGINT","SIGTERM"] as const) process.once(sig, () => { stopped = true })

function usage(pid: number) {
  const path = "/proc/" + pid
  const text = readFileSync(path + "/smaps_rollup", "utf8")
  const pssKiB = Number(text.match(/^Pss:\s+(\d+)/m)?.[1])
  assert.ok(pssKiB > 0)
  return { pid, pssKiB, fds: readdirSync(path + "/fd").length }
}

let messages = 0
let cycles = 0
async function sample(phase: string) {
  const state = JSON.parse(await cli("status"))
  const rust = usage(host.pid!)
  const node = state.workerPid ? usage(state.workerPid) : null
  assert.ok(state.openSessions <= 4 && state.activeWork <= 4)
  const relay = gateway ? usage(gateway.process!.pid!) : undefined
  const totalKiB = rust.pssKiB + (node?.pssKiB ?? 0) + (relay?.pssKiB ?? 0)
  const line = { at: new Date().toISOString(), elapsedMs: Date.now()-start, phase, messages, cycles,
    totalKiB, rust, node, relay, openSessions: state.openSessions, activeWork: state.activeWork }
  if (!process.stdout.write(JSON.stringify(line) + "\n")) await once(process.stdout, "drain")
  return state.workerPid as number|null
}

async function main() {
  await gateway?.start()
  const network = gateway?.args ?? ["--listen", "127.0.0.1:0"]
  host = spawn(binary, ["--data-dir", root, "serve", "--worker", entry, ...network,
    "--idle-seconds", String(idle)], { env, stdio: ["ignore","ignore","inherit"] })
  for (let i=0; i<500 && !existsSync(join(root, "runtime.sock")); i++) await sleep(10)
  if (gateway) {
    for (let i=0; i<100 && JSON.parse(await cli("status")).relay.state !== "online"; i++) await sleep(50)
    assert.equal(JSON.parse(await cli("status")).relay.state, "online")
  }
  for (let i=0;i<4;i++) await cli("create", "test"+i, "--provider","faux","--model","faux-1")
  assert.equal(await sample("cold"), null)
  const invite = gateway ? await cli("pair","--relay") : await cli("pair","--host","127.0.0.1")
  const { request, watch } = await pairPhone(root, invite, gateway)
  let pid: number|null = null
  let nextIdle = start + 3600000
  while (!stopped && Date.now() < end) {
    const bot = "test" + messages%4
    const text = "message-" + String(messages).padStart(6,"0")
    const send = {command:"send",bot,text,requestId:randomUUID()}
    const { workId } = await request(send)
    if (messages%10 === 0) assert.equal((await request(send)).workId, workId)
    const result = await watch(workId)
    assert.equal(result.reply?.text, "收到：" + text)
    assert.equal(result.workId,workId)
    if (messages%10===0) assert.equal((await request({command:"history",bot,limit:1}))[0].workId,workId)
    messages++
    const current = await sample("reply")
    assert.ok(current)
    if (pid !== null) assert.equal(pid, current, "worker unexpectedly restarted")
    pid = current
    if (Date.now()>=nextIdle) {
      await sleep((idle+2)*1000)
      cycles++
      assert.equal(await sample("idle"), null)
      pid = null
      nextIdle += 3600000
    } else await sleep(Math.min(interval*1000, Math.max(end-Date.now(),0)))
  }
  if (!stopped && pid) {
    await sleep((idle+2)*1000)
    cycles++
    assert.equal(await sample("idle"), null)
  }
  await request({command:"unpair"})
  await sample(stopped ? "cancelled" : "complete")
}

try { await main() }
finally {
  await Promise.all([stop(host!), stop(gateway?.process)])
  rmSync(root,{recursive:true,force:true})
}
