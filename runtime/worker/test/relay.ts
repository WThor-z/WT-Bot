// Shared by the opt-in Android and Linux soak tests. No dependency on a user profile.
import assert from "node:assert/strict"
import { execFile, spawn, type ChildProcess } from "node:child_process"
import { once } from "node:events"
import { join } from "node:path"
import { promisify } from "node:util"

export async function stop(proc?: ChildProcess) {
  if (!proc || proc.exitCode !== null || proc.signalCode !== null) return
  const done = once(proc, "exit")
  proc.kill("SIGTERM")
  await done
}

export class TestRelay {
  readonly dir: string
  readonly binary: string
  process?: ChildProcess
  port = 0

  constructor(binary: string, root: string) {
    this.dir = join(root, "gateway")
    this.binary = binary
  }

  get args() {
    return ["--relay", "wss://127.0.0.1:" + this.port + "/",
      "--relay-key-file", join(this.dir, "desktop.key"), "--relay-cert", join(this.dir, "relay.der")]
  }

  async start() {
    const env = { PATH: process.env.PATH }
    if (!this.port) {
      await promisify(execFile)(this.binary, ["relay-init", "--dir", this.dir, "--host", "127.0.0.1"],
        { env, timeout: 5000 })
    }
    const proc = spawn(this.binary, ["relay", "--dir", this.dir, "--bind", "127.0.0.1:" + this.port],
      { env, stdio: ["ignore", "pipe", "inherit"] })
    this.process = proc
    const [line] = await once(proc.stdout, "data", { signal: AbortSignal.timeout(5000) })
    const bound = Number(/relay listening on 127\.0\.0\.1:(\d+)/.exec(String(line))?.[1])
    assert.ok(bound > 0 && (!this.port || this.port === bound))
    this.port = bound
  }
}
