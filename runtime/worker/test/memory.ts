// Linux. Run against the release binary, never an existing data directory or a paid provider.
// Stream JSON lines so a multi-day measurement does not keep samples in memory.
import assert from "node:assert/strict"
import { execFile, spawn } from "node:child_process"
import { once } from "node:events"
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { setTimeout as sleep } from "node:timers/promises"
import { fileURLToPath } from "node:url"
import { promisify } from "node:util"

const binary = fileURLToPath(new URL("../../target/release/wtbot-runtime", import.meta.url))
const entry = fileURLToPath(new URL("../dist/index.js", import.meta.url))
const [rounds = 50, concurrency = 4, cycles = 1] = process.argv.slice(2).map(Number)
assert.ok([rounds, concurrency, cycles].every(n => Number.isSafeInteger(n) && n > 0))
assert.ok(concurrency <= 8)
assert.ok(existsSync(binary) && existsSync(entry), "Build the release host and worker first")
const bots = Array.from({length:concurrency}, (_,i) => "bot-" + i)
const root = mkdtempSync(join(tmpdir(), "wtbot-memory-"))
const args = ["--data-dir", root]
const env = { PATH: process.env.PATH, WTBOT_TEST_FAUX: "1" }
const cli = promisify(execFile)
const run = async (...cmd:string[]) => (await cli(binary, [...args, ...cmd], { env, timeout: 60_000 })).stdout.trim()
const host = spawn(binary, [...args, "serve", "--idle-seconds", "2", "--worker", entry],
  { env, stdio: ["ignore", "ignore", "inherit"] })
const exited = once(host, "exit")
const start = Date.now()
let stopping = false
for (const sig of ["SIGINT","SIGTERM"] as const) process.once(sig, () => { stopping = true })

function usage(pid:number) {
  const proc = "/proc/" + pid
  const stats = readFileSync(proc + "/smaps_rollup", "utf8")
  const pssKiB = Number(stats.match(/^Pss:\s+(\d+)/m)?.[1])
  assert.ok(pssKiB > 0)
  return { pid, pssKiB, fds: readdirSync(proc + "/fd").length }
}

async function sample(phase:string, cycle:number, round:number) {
  const status = JSON.parse(await run("status"))
  assert.ok(status.openSessions <= 4 && status.activeWork <= 4)
  const rust = usage(host.pid!)
  const node = status.workerPid ? usage(status.workerPid) : null
  const totalKiB = rust.pssKiB + (node?.pssKiB ?? 0)
  const record = { ms: Date.now() - start, phase, cycle, round, totalKiB, rust, node, ...status }
  if (!process.stdout.write(JSON.stringify(record) + "\n")) await once(process.stdout, "drain")
  return status.workerPid
}

try {
  for (let i=0; i<500 && !existsSync(join(root, "runtime.sock")); i++) await sleep(10)
  for (const bot of bots) await run("create", bot, "--provider", "faux", "--model", "faux-1")
  assert.equal(await sample("cold", 0, 0), null)
  for (let cycle=1; cycle<=cycles && !stopping; cycle++) {
    let worker: number | undefined
    for (let round=1; round<=rounds && !stopping; round++) {
      const text = "message-" + String(round).padStart(6, "0")
      await Promise.all(bots.map(async bot => {
        assert.equal(await run("ask", bot, text), "收到：" + text)
      }))
      const pid = await sample("batch", cycle, round)
      assert.ok(pid)
      if (worker) assert.equal(pid, worker, "unexpected worker replacement")
      worker = pid
    }
    await sleep(3000)
    assert.equal(await sample("idle", cycle, 0), null, "worker did not exit")
  }
} finally {
  host.kill("SIGTERM")
  await exited
  rmSync(root, {recursive:true, force:true})
}
