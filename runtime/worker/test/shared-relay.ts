// Two independent desktops and paired TLS clients using one release relay.
// Run from runtime/ with node worker/test/shared-relay.ts after a release build.
import assert from "node:assert/strict"
import { execFile, spawn, type ChildProcess } from "node:child_process"
import { randomUUID, randomBytes } from "node:crypto"
import { existsSync, mkdtempSync, rmSync, mkdirSync, writeFileSync, unlinkSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { setTimeout as sleep } from "node:timers/promises"
import { fileURLToPath } from "node:url"
import { promisify } from "node:util"
import { pairPhone, TestRelay, stop } from "./relay.ts"

const binary = fileURLToPath(new URL("../../target/release/wtbot-runtime", import.meta.url))
const worker = fileURLToPath(new URL("../dist/index.js", import.meta.url))
const root = mkdtempSync(join(tmpdir(), "wtbot-shared-"))
const env = { PATH: process.env.PATH, WTBOT_TEST_FAUX: "1" }
const relay = new TestRelay(binary, root)
const hosts: ChildProcess[] = []
const run = async (...args: string[]) =>
  (await promisify(execFile)(binary, args, { env, timeout: 10000 })).stdout.trim()


async function start(name: string, file: string) {
  const data = join(root, name)
  const args = ["--data-dir", data]
  const host = spawn(binary, [...args, "serve", "--worker", worker, ...relay.desktopArgs(file)],
    { env, stdio: ["ignore", "ignore", "inherit"] })
  hosts.push(host)
  const wait = async (state: string) => {
    for (let i = 0; i < 200; i++) {
      assert.equal(host.exitCode, null)
      if (existsSync(join(data, "runtime.sock")) && JSON.parse(await run(...args, "status")).relay.state === state) return
      await sleep(50)
    }
    throw new Error(name + " failed to reach " + state)
  }
  await wait("online")
  await run(...args, "create", "reader", "--provider", "faux", "--model", "faux-1")
  const phone = await pairPhone(data, await run(...args, "pair", "--relay"), relay)
  return { ...phone, wait }
}

const bot = "reader"
const history = { command: "history", bot, limit: 5 }
const requestId = randomUUID()
async function send(phone: Awaited<ReturnType<typeof start>>, text: string) {
  const { workId } = await phone.request({ command: "send", bot, text, requestId })
  const work = await phone.watch(workId)
  assert.equal(work.reply?.text, "收到：" + text)
  return workId
}

try {
  await relay.start()
  const a = await start("first", "desktop.key")
  // Compatibility with self-hosted 0.6.1 registration files.
  mkdirSync(join(relay.dir,"desktops"),{mode:0o700})
  const key = join(relay.dir, "desktops/second.key")
  writeFileSync(key,randomBytes(32).toString("base64url"), { mode:0o600, flag:"wx" })
  const b = await start("second", "desktops/second.key")
  const [first, second] = await Promise.all([send(a, "one"), send(b, "two")])
  assert.notEqual(first, second)
  await stop(relay.process)
  await Promise.all([a.wait("unavailable"), b.wait("unavailable")])
  await relay.start()
  await Promise.all([a.wait("online"), b.wait("online")])
  assert.deepEqual((await a.request(history)).map((w: {workId:string}) => w.workId), [first])
  assert.deepEqual((await b.request(history)).map((w: {workId:string}) => w.workId), [second])
  unlinkSync(key)
  await b.wait("denied")
  await assert.rejects(b.request(history))
  assert.equal((await a.request(history))[0].workId, first)
  console.log("Two desktops, same bot and request IDs, separate replies and histories. Restart and selective revocation passed.")
} finally {
  await Promise.all([...hosts.map(stop), stop(relay.process)])
  rmSync(root, {recursive:true, force:true})
}
