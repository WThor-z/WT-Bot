import { resolveModel } from "./library.js"
import { randomUUID } from "node:crypto"
import { lstatSync, mkdirSync } from "node:fs"
import { join } from "node:path"
import { BACKGROUND_CONTEXT as ctx } from "@earendil-works/chord/context"
import {
  AssistantEntry, createRegistry, defineDoc, Harness, LiveDoc, ROOT_CONVERSATION_ID, UserEntry,
  type Conversation, type DocumentWatch, type LiveState, type SubmissionId, type SubmissionRecord,
} from "@earendil-works/pi-durable"
import { openNodeSqliteStorage } from "@earendil-works/pi-durable/storage/sqlite/node"
import { ModelGate, validateScope } from "./models.js"
import { MAX_FRAME, type Pipe } from "./pipe.js"
import { ensure, Fault, type Args, type Config, type Result, type Scope, type Wake } from "./protocol.js"

const binding = defineDoc({
  kind: "wt.binding", version: 1, scope: "conversation", history: "latest", fork: "initial",
  initial: () => ({ sessionId: "", botId: "", epoch: 0 }),
  checkpointWhen: () => true,
})

function databasePath(sessionId: string, create: boolean) {
  ensure(/^[a-zA-Z0-9_-]{1,128}$/.test(sessionId))
  const directory = join("sessions", sessionId)
  for (const path of ["sessions", directory]) {
    const info = lstatSync(path, { throwIfNoEntry: false })
    if (!info && create) mkdirSync(path, { mode: 0o700 })
    else ensure(info?.isDirectory(), "blocked")
  }
  const path = join(directory, "pi.sqlite")
  for (const suffix of ["", "-wal", "-shm", "-journal"]) {
    const info = lstatSync(path + suffix, { throwIfNoEntry: false })
    if (!info) ensure(suffix !== "" || create, "blocked")
    else ensure(info.isFile() && info.nlink === 1 && (suffix !== "" || info.size > 0 || create), "blocked")
  }
  return path
}

function agent(config: Config) {
  const { provider, modelId, instructions } = config
  const thinkingLevel = config.provider.startsWith("wt:") ? resolveModel(config).thinking :
    config.thinking === "default" ? undefined : config.thinking
  return { model: { provider, modelId }, instructions, thinkingLevel, tools: [], extensions: [], maxTurns: 1 }
}

type Checked = { workId: string; id: SubmissionId }
type Active = Checked & { watch?: DocumentWatch<LiveState>; settled?: boolean }

export class Chat {
  private harness!: Harness
  private conversation!: Conversation
  private gate: ModelGate
  private models?: ReturnType<ModelGate["models"]>
  private original: Config
  private botId: string
  private seq = 0
  private active?: Active
  private checked?: Checked
  private closing?: { token: string; wake: Wake }
  private opened = false

  constructor(readonly scope: Scope, private pipe: Pipe, config: Config) {
    this.botId = config.botId
    this.gate = new ModelGate(pipe, scope)
    validateScope(config)
    this.original = config
  }

  private currentModels() {
    return this.models ??= this.gate.models(this.original)
  }

  async open({ conversationId, config }: Args<"open">): Promise<Result<"open">> {
    const { sessionId, epoch } = this.scope
    ensure(conversationId === null || conversationId === ROOT_CONVERSATION_ID, "blocked")
    // New stores require a usable model. Existing stores can be inspected
    // without credentials, even after the selected provider has changed.
    if (conversationId === null) this.currentModels()
    const path = databasePath(sessionId, conversationId === null)
    const storage = await openNodeSqliteStorage(path, { busyTimeoutMs: 250 })
    try {
      this.harness = await Harness.open(storage, {
        models: () => this.currentModels(), registry: createRegistry(),
        settings: {
          extensions: [], stream: { maxRetries: 0, timeoutMs: 120_000 },
          contextRetentionMs: 30_000, documentRetentionMs: 30_000,
          compaction: { backgroundTokens: 0 }, progress: { partialIntervalMs: 50 },
        },
        onWake: () => {
          if (!this.opened) return
          this.closing = undefined
          this.pipe.forgetProgress(this.scope.sessionId)
          this.pipe.send({ v: 1, kind: "event", event: "wake", scope: this.scope, seq: ++this.seq, body: this.wake() })
        },
      }, ctx)
      const c = conversationId === null
        ? await this.harness.root(ctx, {
          agent: agent(config),
          init: async (tx, id) => {
            const doc = await tx.doc(binding, id)
            doc.sessionId = sessionId
            doc.botId = this.botId
          },
        })
        : await this.harness.conversation(ROOT_CONVERSATION_ID, ctx)
      ensure(c, "blocked")
      await c.commit(async tx => {
        const doc = await tx.doc(binding, c.id)
        ensure(doc.sessionId === sessionId && doc.botId === this.botId, "blocked")
        ensure(doc.epoch < epoch, "stale_epoch")
        doc.epoch = epoch
      }, ctx)
      this.conversation = c
      this.opened = true
      return { conversationId: c.id, wake: this.wake() }
    } catch (error) {
      await (this.harness ?? storage).close(ctx)
      throw error
    }
  }

  private wake(): Wake {
    const { active, at } = this.harness.wake()
    return { active, atMs: at ?? null }
  }

  private async live() {
    const state = await this.harness.snapshot(LiveDoc, this.conversation.id, ctx)
    ensure(state, "storage_error")
    return state
  }

  private lookup(workId: string) {
    return this.conversation.commit(tx => tx.submissionByRequest(this.conversation.id, workId), ctx)
  }

  private async receipt(record: SubmissionRecord): Promise<Result<"submit">> {
    ensure(record.type === "input", "conflict")
    const { status, id: submissionId } = record
    if (status === "queued" || status === "placed") return { status, submissionId }
    if (status === "unanswered") return { status, submissionId, reason: record.reason }
    const answerId = record.answer
    const entry = await this.conversation.commit(tx => tx.entry(AssistantEntry, answerId), ctx)
    const message = entry?.model?.[0]
    ensure(entry?.conversationId === this.conversation.id && message?.role === "assistant", "storage_error")
    const text = message.content.map(block => block.type === "text" ? block.text : "").join("")
    // Reserve envelope space even for escaped work ids. The complete entry remains in Pi.
    if (text.length > MAX_FRAME || Buffer.byteLength(JSON.stringify(text)) > MAX_FRAME - 4096) {
      return { status: "unanswered", submissionId, reason: "output_too_large" }
    }
    // Keep billing data, provider extensions and hidden reasoning out of the phone's history.
    const { input, output, cacheRead, cacheWrite, totalTokens } = message.usage ?? {}
    const counts = { input, output, cacheRead, cacheWrite, totalTokens }
    const usage = message.provider !== "faux" && totalTokens > 0 &&
      Object.values(counts).every(n => Number.isSafeInteger(n) && n >= 0)
      ? counts : undefined
    return { status, submissionId, answerId, output: { kind: "inline", text, usage }, stopReason: message.stopReason }
  }

  async inspect(workId: string): Promise<Result<"inspect">> {
    const record = await this.lookup(workId)
    this.checked = !this.active && (record?.status === "placed" || record?.status === "queued")
      ? { workId, id: record.id } : undefined
    const submission = record ? await this.receipt(record) : { status: "absent" as const }
    return { submission, busy: !!(await this.live()).run, wake: this.wake() }
  }

  async submit({ workId, config, input }: Args<"submit">): Promise<Result<"submit">> {
    ensure(!this.closing, "busy")
    ensure(config.botId === this.botId, "conflict")
    const prior = await this.lookup(workId)
    if (prior) {
      if (prior.type === "input" && prior.entry) {
        const entryId = prior.entry
        const entry = await this.conversation.commit(tx => tx.entry(UserEntry, entryId), ctx)
        const content = entry?.model?.[0]?.content
        const text = typeof content === "string" ? content : content?.map(b => b.type === "text" ? b.text : "").join("")
        ensure(input.text === text, "conflict")
      }
      return this.receipt(prior)
    }
    ensure(!this.active && !this.gate.busy && !(await this.live()).run, "busy")
    this.models = this.gate.models(config)
    const next = agent(config)
    // configure is a patch. Explicit null clears a previous override on return to default.
    await this.conversation.configure({ ...next, thinkingLevel: next.thinkingLevel ?? null }, ctx)
    this.gate.workId = workId
    const submission = await this.conversation.submit({
      type: "input", requestId: workId, content: input.text, whenBusy: "reject",
    }, ctx)
    this.listen({ workId, id: submission.id })
    return this.receipt(await submission.status(ctx))
  }

  // The wait is detached from the per-session request line so that stop and ACKs keep flowing.
  private listen(work: Checked) {
    if (this.active) {
      ensure(this.active.id === work.id && this.active.workId === work.workId, "busy")
      return
    }
    this.checked = undefined
    this.gate.workId = work.workId
    const active: Active = { ...work }
    this.active = active
    void this.deliver(active).catch(() => {
      if (this.opened) this.pipe.fatal()
    })
  }

  private async deliver(active: Active) {
    const submission = await this.harness.submission(active.id, ctx)
    ensure(submission, "storage_error")
    const record = await submission.wait(ctx)
    ensure(record.requestId === active.workId && record.conversationId === this.conversation.id, "conflict")
    active.settled = true
    await this.unwatch(active)
    const result = await this.receipt(record)
    ensure(result.status === "done" || result.status === "unanswered", "storage_error")
    try {
      await this.pipe.call("settled", this.scope, { workId: active.workId, ...result })
    } catch (error) {
      // Only the host's explicit conflict response guarantees durable
      // isolation. Internal consistency errors still need recovery.
      if (error instanceof Fault && error.code === "conflict") return
      throw error
    }
    this.active = undefined
    this.gate.workId = undefined
  }

  async resume(): Promise<Wake> {
    ensure(!this.closing, "busy")
    const { submissions } = await this.harness.inspect(ctx)
    ensure(submissions.every(s => s.id === (this.active ?? this.checked)?.id), "blocked")
    if (this.checked) {
      this.currentModels()
      this.listen(this.checked)
    }
    this.harness.resume()
    return this.wake()
  }

  async stop(workId: string): Promise<Result<"stop">> {
    const record = await this.lookup(workId)
    if (!record) return { outcome: "absent" }
    if (record.status === "done" || record.status === "unanswered") return { outcome: "settled" }
    if (this.active && this.active.id !== record.id) return { outcome: "not_current" }
    const alreadyListening = !!this.active
    this.closing = undefined
    if (record.status === "queued") {
      const submission = await this.harness.submission(record.id, ctx)
      ensure(submission, "storage_error")
      const result = await submission.abort(ctx)
      if (result === "already_placed") return this.stop(workId)
      if (result === "settled") return { outcome: "settled" }
    } else {
      const run = (await this.live()).run
      if (run?.inputs.length !== 1 || run.inputs[0] !== record.id) return { outcome: "not_current" }
      await this.conversation.abort(ctx)
    }
    if (!alreadyListening) this.listen({ workId, id: record.id })
    return { outcome: "stopping" }
  }

  private async unwatch(active: Active) {
    const watch = active.watch
    active.watch = undefined
    this.pipe.forgetProgress(this.scope.sessionId)
    await watch?.stop()
  }

  async watch({ workId, enabled }: Args<"watch">) {
    const active = this.active
    if (!active || active.workId !== workId || active.settled) return
    if (!enabled) return this.unwatch(active)
    if (active.watch) return
    // Observe only pi.live. Mounting a conversation also reads a transcript window.
    const watch = await this.harness.watchDoc(LiveDoc, this.conversation.id, ctx)
    ensure(watch, "storage_error")
    if (active.settled) {
      await watch.stop()
      return
    }
    active.watch = watch
    const publish = (value: Readonly<LiveState>) => {
      if (active.watch !== watch || active.settled || !value.run?.inputs.includes(active.id)) return
      const text = value.generation?.message?.content.map(b => b.type === "text" ? b.text : "").join("")
      if (text) this.pipe.send({
        v: 1, kind: "event", event: "progress", scope: this.scope, seq: ++this.seq, body: { workId, text },
      }, this.scope.sessionId)
    }
    publish(watch.value)
    watch.start(async update => { if (update.kind === "value") publish(update.value) })
  }

  private async ready() {
    if (this.active || this.gate.busy || this.wake().active) return false
    const { tasks, submissions } = await this.harness.inspect(ctx)
    return !tasks.length && !submissions.length && !(await this.live()).run && !this.wake().active
  }

  async prepareClose(): Promise<Result<"prepareClose">> {
    this.closing = undefined
    if (!await this.ready()) return { ready: false }
    this.closing = { token: randomUUID(), wake: this.wake() }
    return { ready: true, ...this.closing }
  }

  // An isolated store keeps its unfinished durable tasks for manual repair.
  // Unlike a clean close, it must not report an idle checkpoint to the host.
  async isolate() {
    this.opened = false
    if (this.active) await this.unwatch(this.active)
    await this.harness.close(ctx)
  }

  async close(token: string) {
    const staged = this.closing
    try {
      ensure(staged && token === staged.token, "conflict")
      ensure(await this.ready() && staged === this.closing && this.wake().atMs === staged.wake.atMs, "busy")
    } finally {
      this.closing = undefined
    }
    this.opened = false
    await this.harness.close(ctx)
  }
}
