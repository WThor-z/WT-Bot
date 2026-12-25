// Shared by the opt-in Android and Linux soak tests. No dependency on a user profile.
import assert from "node:assert/strict"
import { execFile, spawn, type ChildProcess } from "node:child_process"
import { once } from "node:events"
import { X509Certificate } from "node:crypto"
import { readFileSync } from "node:fs"
import { DatabaseSync } from "node:sqlite"
import { connect } from "node:tls"
import WebSocket, { createWebSocketStream } from "ws"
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

  get args() { return this.desktopArgs("desktop.key") }

  desktopArgs(file: string) {
    return ["--relay", "wss://127.0.0.1:" + this.port + "/",
      "--relay-key-file", join(this.dir, file), "--relay-cert", join(this.dir, "relay.der")]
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

// The caller owns both ends and supplies only disposable test directories.
export async function pairPhone(root: string, invite: string, gateway: TestRelay|null) {
  const { port, pin, secret, relay } = JSON.parse(Buffer.from(invite.split(".")[1]!, "base64url").toString())
  // The test owns both endpoints. Read only this temporary host's public certificate.
  const db = new DatabaseSync(join(root,"mobile.sqlite"),{readOnly:true})
  const cert = new X509Certificate(db.prepare("SELECT cert FROM identity WHERE id=1").get()!.cert as Uint8Array)
  db.close()
  assert.equal(cert.fingerprint256.replaceAll(":","").toLowerCase(),pin)

  const outer = gateway ? new X509Certificate(readFileSync(join(gateway.dir,"relay.der"))) : null
  async function tunnel() {
    assert.ok(outer)
    const ws = new WebSocket(relay.url, { ca: outer.toString(), perMessageDeflate:false,
      handshakeTimeout:10000, maxPayload:16384 })
    try {
      await once(ws,"open")
      ws.send(JSON.stringify({ op:"connect", route:relay.route, access:relay.access }))
      const [first] = await once(ws,"message",{signal:AbortSignal.timeout(15000)})
      assert.equal(JSON.parse(String(first)).op,"ready")
      return createWebSocketStream(ws)
    } catch (e) {
      ws.terminate()
      throw e
    }
  }
  async function rpc(body: object, watch = false) {
    const endpoint = gateway ? {socket:await tunnel()} : { host:"127.0.0.1", port }
    const conn = connect({ ...endpoint, servername:"wtbot.local", ca:cert.toString() })
    conn.setTimeout(30000,()=>conn.destroy(new Error("TLS sample timed out")))
    try {
      await once(conn,"secureConnect")
      const payload = Buffer.from(JSON.stringify(body))
      const length = Buffer.alloc(4)
      length.writeUInt32BE(payload.length)
      conn.write(Buffer.concat([length,payload]))
      let data = Buffer.alloc(0)
      for await (const chunk of conn) {
        data = Buffer.concat([data,chunk])
        while (data.length>=4) {
          const n = data.readUInt32BE()
          assert.ok(n>0 && n<=8*1024*1024)
          if (data.length<n+4) break
          const frame = JSON.parse(data.subarray(4,n+4).toString())
          data = data.subarray(n+4)
          if (frame.error) throw new Error("host returned " + frame.error)
          if (!watch) return frame.data
          if (frame.data.event === "state" && frame.data.work.finishedAtMs) return frame.data.work
        }
      }
      throw new Error("incomplete response")
    } finally { conn.destroy() }
  }

  const { token, relayAccess } = await rpc({command:"pair", secret, name:"isolated soak"})
  if (gateway) relay.access = relayAccess
  const request = (request:object) => rpc({token,request})
  return { request, watch: (id: string) => rpc({token,request:{command:"watch",id}}, true) }
}
