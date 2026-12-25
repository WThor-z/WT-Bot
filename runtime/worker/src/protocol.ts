import type { ToWorker, ToHost } from "./ipc-v1.js"

export type HostCall = Extract<ToWorker, { kind: "call" }>
export type SessionCall = Exclude<HostCall, { scope: null }>
export type WorkerCall = Extract<ToHost, { kind: "call" }>
export type WorkerReply = Exclude<ToWorker, HostCall>
export type Scope = SessionCall["scope"]
export type Code = Extract<ToHost, { kind: "error" }>["code"]
export type Args<K extends HostCall["method"]> = Extract<HostCall, { method: K }>["body"]
export type Result<K extends HostCall["method"]> = Extract<ToHost, { kind: "result"; method: K }>["body"]
export type Config = Args<"open">["config"]
export type Wake = Result<"resume">

export class Fault extends Error {
  constructor(readonly code: Code) { super(code) }
}

export function ensure(value: unknown, code: Code = "invalid"): asserts value {
  if (!value) throw new Fault(code)
}

function object(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value)
}

function fields(value: unknown, keys: string): value is Record<string, unknown> {
  if (!object(value)) return false
  const wanted = keys.split(" ")
  return Object.keys(value).length === wanted.length && wanted.every(k => Object.hasOwn(value, k))
}

function id(value: unknown): value is string {
  return typeof value === "string" && value.length > 0 && value.length <= 256 && !value.includes("\0")
}

function positive(value: unknown): value is number {
  return typeof value === "number" && value > 0 && Number.isSafeInteger(value)
}

function scope(value: unknown): value is Scope {
  return fields(value, "sessionId epoch") && id(value.sessionId) && positive(value.epoch)
}

function config(value: unknown): value is Config {
  if (!object(value)) return false
  const { displayName, avatar, thinking, ...required } = value
  return fields(required, "botId version provider modelId credentialRef instructions workspaceId tools extensions")
    && (displayName === undefined || id(displayName))
    && (avatar === undefined || (typeof avatar === "string" && Array.from(avatar).length <= 8))
    && (thinking === undefined || ["default", "off", "minimal", "low", "medium", "high", "xhigh", "max"].some(v => v === thinking))
    && id(value.botId) && positive(value.version) && id(value.provider) && id(value.modelId)
    && id(value.credentialRef) && typeof value.instructions === "string" && id(value.workspaceId)
    && Array.isArray(value.tools) && value.tools.every(id)
    && Array.isArray(value.extensions) && value.extensions.every(id)
}

function validBody(method: string, body: unknown): boolean {
  switch (method) {
    case "ping":
    case "shutdown":
    case "isolate":
    case "prepareClose":
    case "resume":
      return body === null
    case "hello":
      return fields(body, "role workerId") && id(body.workerId) && (body.role === "chat" || body.role === "job")
    case "open":
      return fields(body, "conversationId config") && config(body.config)
        && (body.conversationId === null || positive(body.conversationId))
    case "inspect":
    case "stop":
      return fields(body, "workId") && id(body.workId)
    case "submit": {
      if (!fields(body, "workId config input") || !id(body.workId) || !config(body.config)) return false
      const input = body.input
      return (fields(input, "text") || (fields(input, "text files") && Array.isArray(input.files) && !input.files.length))
        && typeof input.text === "string" && input.text.trim().length > 0
    }
    case "watch":
      return fields(body, "workId enabled") && id(body.workId) && typeof body.enabled === "boolean"
    case "close":
      return fields(body, "token") && id(body.token)
    case "signal":
      return fields(body, "workId operationId taskId key decision") && id(body.workId)
        && id(body.operationId) && positive(body.taskId) && id(body.key)
        && ["approved", "denied", "expired", "superseded"].some(s => s === body.decision)
    default: return false
  }
}

export function parseCall(value: unknown): HostCall {
  ensure(fields(value, "v kind id method scope body") && value.kind === "call" && typeof value.method === "string")
  ensure(value.v === 1, "incompatible")
  ensure(id(value.id) && value.id.startsWith("h-") && value.id.length > 2)
  const processCall = ["hello", "ping", "shutdown"].includes(value.method)
  ensure(processCall ? value.scope === null : scope(value.scope))
  ensure(validBody(value.method, value.body))
  return value as HostCall
}

// An invalid body may be rejected without trusting arbitrary scope or id fields.
export function errorReply(value: unknown, code: Code) {
  if (!object(value) || !id(value.id) || !value.id.startsWith("h-") || !id(value.method)
    || !(value.scope === null || scope(value.scope))) throw new Fault("invalid")
  return { v: 1, kind: "error", id: value.id, method: value.method, scope: value.scope, code }
}

export function parseReply(value: unknown): WorkerReply | undefined {
  if (!object(value) || value.kind === "call") return undefined
  ensure(value.v === 1 && id(value.id) && value.id.startsWith("w-") && scope(value.scope))
  ensure(value.method === "permit" || value.method === "release" || value.method === "settled")
  if (value.kind === "error") {
    ensure(fields(value, "v kind id method scope code"))
    ensure(["invalid", "incompatible", "stale_epoch", "busy", "conflict", "storage_error",
      "unavailable", "blocked", "unauthorized", "too_large"].some(code => code === value.code))
  } else {
    ensure(value.kind === "result" && fields(value, "v kind id method scope body"))
    const body = value.body
    if (value.method === "permit") {
      ensure((fields(body, "granted permitId") && body.granted === true && id(body.permitId))
        || (fields(body, "granted retryAfterMs") && body.granted === false
          && (body.retryAfterMs === 0 || positive(body.retryAfterMs))))
    } else {
      ensure(fields(body, "ok") && body.ok === true)
    }
  }
  return value as WorkerReply
}
