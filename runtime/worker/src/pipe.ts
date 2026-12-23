import { ensure, Fault, parseReply, type Scope, type WorkerCall, type WorkerReply } from "./protocol.js"

export const MAX_FRAME = 1024 * 1024
const IO_TIMEOUT = 30_000

export async function* frames(input: NodeJS.ReadableStream) {
  const decoder = new TextDecoder("utf-8", { fatal: true })
  const header = Buffer.alloc(4)
  let payload: Buffer | undefined
  let filled = 0
  for await (const chunk of input) {
    ensure(Buffer.isBuffer(chunk))
    let offset = 0
    while (offset < chunk.length) {
      const target = payload ?? header
      const n = chunk.copy(target, filled, offset)
      offset += n
      filled += n
      if (filled < target.length) continue
      filled = 0
      if (!payload) {
        const bytes = header.readUInt32BE()
        ensure(bytes > 0 && bytes <= MAX_FRAME)
        payload = Buffer.allocUnsafe(bytes)
      } else {
        const raw: unknown = JSON.parse(decoder.decode(payload))
        yield { raw, bytes: payload.length }
        payload = undefined
      }
    }
  }
  ensure(filled === 0 && payload === undefined)
}

type Operation = "permit" | "release" | "settled"
type Reply = Extract<WorkerReply, { kind: "result" }>
type Responses = { [K in Operation]: Extract<Reply, { method: K }>["body"] }
type Pending = {
  scope: Scope
  method: Operation
  complete: (value: Reply["body"]) => void
  fail: (error: Error) => void
  timeout: NodeJS.Timeout
}

export class Pipe {
  private pending = new Map<string, Pending>()
  private sequence = 0
  private queue: Buffer[] = []
  private queuedBytes = 0
  private progress = new Map<string, Buffer>()
  private progressBytes = 0
  private writing = false
  private draining = false

  constructor(readonly fatal: () => void) {}

  get waiting() { return this.pending.size > 0 }

  // All responses, wake notifications and non-droppable calls are written before snapshots.
  send(value: object, progressKey?: string) {
    if (this.draining) return
    const json = JSON.stringify(value)
    const length = Buffer.byteLength(json)
    if (progressKey) {
      this.forgetProgress(progressKey)
      if (length > MAX_FRAME || this.queue.length + this.progress.size >= 32
        || this.queuedBytes + this.progressBytes + length > 4 * MAX_FRAME) return
    } else {
      if (length > MAX_FRAME || this.queue.length >= 40 || this.queuedBytes + length > 6 * MAX_FRAME) {
        return this.fatal()
      }
      if (this.queue.length + this.progress.size >= 40
        || this.queuedBytes + this.progressBytes + length > 6 * MAX_FRAME) {
        this.progress.clear()
        this.progressBytes = 0
      }
    }
    const frame = Buffer.allocUnsafe(length + 4)
    frame.writeUInt32BE(length)
    frame.write(json, 4)
    if (progressKey) {
      this.progress.set(progressKey, frame)
      this.progressBytes += length
    } else {
      this.queue.push(frame)
      this.queuedBytes += length
    }
    this.flush()
  }

  forgetProgress(key: string) {
    const old = this.progress.get(key)
    if (old) {
      this.progress.delete(key)
      this.progressBytes -= old.length - 4
    }
  }

  private flush() {
    if (this.writing) return
    let frame = this.queue.shift()
    if (frame) {
      this.queuedBytes -= frame.length - 4
    } else {
      const next = this.progress.entries().next().value
      if (!next) {
        if (this.draining) process.exit(0)
        return
      }
      frame = next[1]
      this.forgetProgress(next[0])
    }
    this.writing = true
    const timeout = setTimeout(this.fatal, IO_TIMEOUT)
    process.stdout.write(frame, error => {
      clearTimeout(timeout)
      if (error) return this.fatal()
      this.writing = false
      this.flush()
    })
  }

  end() {
    this.draining = true
    this.flush()
  }

  call<K extends Operation>(method: K, scope: Scope, body: Extract<WorkerCall, { method: K }>["body"]) {
    type Response = Responses[K]
    return new Promise<Response>((resolve, reject) => {
      ensure(!this.draining && this.pending.size < 32, "unavailable")
      const id = "w-" + (++this.sequence)
      const timeout = setTimeout(this.fatal, IO_TIMEOUT)
      this.pending.set(id, { method, scope, complete: value => resolve(value as Response), fail: reject, timeout })
      this.send({ v: 1, kind: "call", id, method, scope, body })
    })
  }

  receive(raw: unknown): boolean {
    const reply = parseReply(raw)
    if (!reply) return false
    const entry = this.pending.get(reply.id)
    ensure(entry && entry.method === reply.method && entry.scope.sessionId === reply.scope.sessionId
      && entry.scope.epoch === reply.scope.epoch)
    clearTimeout(entry.timeout)
    this.pending.delete(reply.id)
    if (reply.kind === "error") entry.fail(new Fault(reply.code))
    else entry.complete(reply.body)
    return true
  }
}
