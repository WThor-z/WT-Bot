import { readFileSync } from "node:fs"
import { ConversationBusy } from "@earendil-works/pi-durable"
import { frames, MAX_FRAME, Pipe } from "./pipe.js"
import { ensure, errorReply, Fault, parseCall, type HostCall, type SessionCall } from "./protocol.js"
import { Chat } from "./session.js"

const piVersion: string = JSON.parse(readFileSync(
  new URL("../package.json", import.meta.resolve("@earendil-works/pi-durable")), "utf8",
)).version
const ack = { ok: true }
const chats = new Map<string, Chat>()
const lines = new Map<string, Promise<void>>()
let greeted = false
let ending = false

function fatal(): never {
  // Do not log prompts, arbitrary peer messages, provider errors or credentials.
  process.stderr.write("worker channel closed unexpectedly\n")
  process.exit(1)
}
const pipe = new Pipe(fatal)
process.stdout.on("error", fatal)
process.on("uncaughtException", fatal)
process.on("unhandledRejection", fatal)
process.umask(0o077)

async function handle(call: SessionCall) {
  const { sessionId, epoch } = call.scope
  const chat = chats.get(sessionId)
  if (call.method === "open") {
    if (chat) throw new Fault(chat.scope.epoch >= epoch ? "stale_epoch" : "busy")
    ensure(chats.size < 4, "busy")
    const opening = new Chat(call.scope, pipe, call.body.config)
    chats.set(sessionId, opening)
    try {
      return await opening.open(call.body)
    } catch (error) {
      chats.delete(sessionId)
      throw error
    }
  }
  ensure(chat?.scope.epoch === epoch, "stale_epoch")
  switch (call.method) {
    case "inspect": return chat.inspect(call.body.workId)
    case "submit": return chat.submit(call.body)
    case "watch": await chat.watch(call.body); return ack
    case "stop": return chat.stop(call.body.workId)
    case "resume": return chat.resume()
    case "signal": throw new Fault("unauthorized")
    case "prepareClose": return chat.prepareClose()
    case "isolate":
      await chat.isolate()
      chats.delete(sessionId)
      return ack
    case "close":
      await chat.close(call.body.token)
      chats.delete(sessionId)
      return ack
  }
}

const ordinary = { count: 0, bytes: 0, maxCount: 32, maxBytes: 4 * MAX_FRAME }
const control = { count: 0, bytes: 0, maxCount: 8, maxBytes: 2 * MAX_FRAME }

function result({ id, method, scope }: HostCall, body: unknown) {
  pipe.send({ v: 1, kind: "result", id, method, scope, body })
}

function dispatch(call: HostCall, bytes: number) {
  if (call.method === "hello") {
    ensure(!greeted && call.body.role === "chat" && piVersion === "1.10.0", "incompatible")
    greeted = true
    return result(call, { workerId: call.body.workerId, piVersion })
  }
  ensure(greeted, "incompatible")
  if (call.method === "ping") return result(call, ack)
  if (call.method === "shutdown") {
    ensure(!chats.size && !lines.size && !pipe.waiting, "busy")
    ending = true
    result(call, ack)
    return pipe.end()
  }

  const budget = ["stop", "signal", "prepareClose", "close", "isolate"].includes(call.method) ? control : ordinary
  ensure(budget.count < budget.maxCount && budget.bytes + bytes <= budget.maxBytes, "busy")
  budget.count++
  budget.bytes += bytes
  const key = call.scope.sessionId
  const previous = lines.get(key) ?? Promise.resolve()
  // Commands on one session are ordered. Host replies bypass this line entirely.
  const task = previous.then(async () => {
    try {
      result(call, await handle(call))
    } catch (error) {
      const code = error instanceof Fault ? error.code : error instanceof ConversationBusy ? "busy" : "storage_error"
      pipe.send(errorReply(call, code))
    } finally {
      budget.count--
      budget.bytes -= bytes
      if (lines.get(key) === task) lines.delete(key)
    }
  })
  lines.set(key, task)
}

async function main() {
  for await (const { raw, bytes } of frames(process.stdin)) {
    if (ending) break
    if (pipe.receive(raw)) continue
    try {
      dispatch(parseCall(raw), bytes)
    } catch (error) {
      pipe.send(errorReply(raw, error instanceof Fault ? error.code : "invalid"))
      if (!greeted) {
        ending = true
        pipe.end()
      }
    }
  }
  // A lost host cannot ACK new effects. Leave the latest SQLite commits for recovery.
  if (!ending) fatal()
}
void main().catch(fatal)
