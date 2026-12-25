// Rust Host 与 TypeScript 执行进程的线格式。数值范围和交接规则见 docs/runtime/ipc.md。
type Id = string
type Scope = { sessionId: Id; epoch: number }
type Role = "chat" | "job"
type Config = {
  botId: Id
  version: number
  provider: string
  modelId: string
  credentialRef: Id
  instructions: string
  displayName?: string
  avatar?: string
  thinking?: "default" | "off" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max"
  workspaceId: Id
  tools: string[]
  extensions: string[]
}
type FileVersion = { fileId: Id; version: Id }
type Quote =
  | { kind: "message"; messageId: Id; startUtf16: number; excerpt: string }
  | { kind: "file"; file: FileVersion; page: number; excerpt: string }
export type Input = { text: string; quote?: Quote; files?: FileVersion[] }
type Usage = { input: number; output: number; cacheRead: number; cacheWrite: number; totalTokens: number }
type Body = { kind: "inline"; text: string; usage?: Usage } | { kind: "object"; objectId: Id; bytes: number }
type Wake = { active: boolean; atMs: number | null }
type Settled =
  | { status: "done"; submissionId: number; answerId: number; output: Body; stopReason: string }
  | { status: "unanswered"; submissionId: number; reason: string; partial?: Body }
type Submission =
  | { status: "queued" | "placed"; submissionId: number }
  | Settled
type Lookup = Submission | { status: "absent" }
type Work = { workId: Id }
type Decision = "approved" | "denied" | "expired" | "superseded"
type Ack = { ok: true }

// 每个方法对应 [请求体, 成功响应体]。null 表示无参数。
type ProcessCalls = {
  hello: [{ role: Role; workerId: Id }, { workerId: Id; piVersion: string }]
  ping: [null, Ack]
  shutdown: [null, Ack]
}

type HostCalls = {
  open: [
    { conversationId: number | null; config: Config },
    { conversationId: number; wake: Wake }
  ]
  inspect: [Work, { submission: Lookup; wake: Wake; busy: boolean }]
  submit: [Work & { config: Config; input: Input }, Submission]
  watch: [Work & { enabled: boolean }, Ack]
  stop: [Work, { outcome: "stopping" | "absent" | "settled" | "not_current" }]
  resume: [null, Wake]
  signal: [
    Work & { operationId: Id; taskId: number; key: string; decision: Decision },
    { outcome: "delivered" | "duplicate" | "invalid" | "closed" | "not_found" }
  ]
  prepareClose: [null, { ready: false } | { ready: true; token: Id; wake: Wake }]
  close: [{ token: Id }, Ack]
  isolate: [null, Ack]
}

type WorkerCalls = {
  settled: [Work & Settled, Ack]
  approval: [
    Work & {
      operationId: Id
      taskId: number
      key: string
      tool: string
      argsDigest: string
      summary: string
      target: string
      expiresAtMs: number
    },
    Ack
  ]
  permit: [
    Work & { resource: "model" | "tool"; attemptId: Id },
    { granted: true; permitId: Id } | { granted: false; retryAfterMs: number }
  ]
  release: [{ permitId: Id }, Ack]
}

type Methods = ProcessCalls & HostCalls & WorkerCalls
type Route<K> = K extends keyof ProcessCalls ? { scope: null } : { scope: Scope }
type Base<K> = Route<K> & { v: 1; id: Id; method: K }
type Call<Keys extends keyof Methods> = {
  [K in Keys]: Base<K> & { kind: "call"; body: Methods[K][0] }
}[Keys]
type Reply<Keys extends keyof Methods> = {
  [K in Keys]: Base<K> & (
    | { kind: "result"; body: Methods[K][1] }
    | { kind: "error"; code: ErrorCode }
  )
}[Keys]
type ErrorCode =
  | "invalid" | "incompatible" | "stale_epoch" | "busy" | "conflict"
  | "storage_error" | "unavailable" | "blocked" | "unauthorized" | "too_large"

type Event = { v: 1; kind: "event"; scope: Scope; seq: number } & (
  | { event: "progress"; body: Work & { text: string } }
  | { event: "wake"; body: Wake }
)

export type ToWorker = Call<keyof ProcessCalls | keyof HostCalls> | Reply<keyof WorkerCalls>
export type ToHost = Call<keyof WorkerCalls> | Reply<keyof ProcessCalls | keyof HostCalls> | Event
