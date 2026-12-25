import assert from "node:assert/strict"
import { spawn } from "node:child_process"
import { once } from "node:events"
import { existsSync, mkdtempSync, readdirSync, readFileSync, readlinkSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import test from "node:test"
import { setTimeout as delay } from "node:timers/promises"
import { fileURLToPath } from "node:url"

const script = fileURLToPath(new URL("../dist/index.js", import.meta.url))
const config = {
  botId: "bot", provider: "faux", modelId: "faux-1", credentialRef: "test", version: 1,
  workspaceId: "default", instructions: "请用中文回复。", tools: [], extensions: [],
}
const scope = { sessionId: "s1", epoch: 1 }
const text = "下一句是春风又绿江南岸，明月何时照我还。"
const submit = (workId, content = text) => ({ workId, config, input: { text: content } })
const hello = { workerId: "worker", role: "chat" }

function frame(value) {
  const bytes = Buffer.from(JSON.stringify(value))
  const size = Buffer.alloc(4)
  size.writeUInt32BE(bytes.length)
  return Buffer.concat([size, bytes])
}

function directory(t) {
  const root = mkdtempSync(join(tmpdir(), "wt-worker-"))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  return root
}

// Real subprocess, disposable data directory, no inherited provider credentials.
class Host {
  messages = []
  id = 0
  constructor(t, cwd, env = { WTBOT_TEST_FAUX: "1" }, args = []) {
    this.child = spawn(process.execPath, [...args, script], { cwd, env, stdio: ["pipe", "pipe", "pipe"] })
    this.exited = once(this.child, "exit")
    t.after(() => this.kill())
    let data = Buffer.alloc(0)
    this.child.stdout.on("data", chunk => {
      data = Buffer.concat([data, chunk])
      while (data.length >= 4) {
        const len = data.readUInt32BE()
        assert.ok(len > 0 && len <= 1 << 20)
        if (data.length < len + 4) break
        const packet = JSON.parse(data.subarray(4, len + 4).toString())
        assert.equal(packet.v, 1)
        this.messages.push(packet)
        data = data.subarray(len + 4)
      }
    })
  }

  async kill() {
    this.child.kill("SIGKILL")
    await this.exited
  }

  async next(predicate) {
    for (let i = 0; i < 1000; i++) {
      const index = this.messages.findIndex(predicate)
      if (index >= 0) return this.messages.splice(index, 1)[0]
      if (this.child.exitCode !== null) break
      await delay(5)
    }
    assert.fail("No matching frame. Queued " + JSON.stringify(this.messages))
  }

  async rpc(method, body, route = scope, error) {
    const id = "h-" + (++this.id)
    this.child.stdin.write(frame({ v: 1, kind: "call", method, id, scope: route, body }))
    const message = await this.next(m => m.id === id)
    assert.equal(message.method, method)
    assert.deepEqual(message.scope, route)
    assert.equal(message.kind, error ? "error" : "result", JSON.stringify(message))
    assert.equal(message.code, error)
    return message.body
  }

  async fromWorker(method, route = scope) {
    const call = await this.next(m => m.kind === "call" && m.method === method && m.scope.sessionId === route.sessionId)
    assert.match(call.id, /^w-.+/)
    assert.deepEqual(call.scope, route)
    return call
  }

  reply(call, body = { ok: true }) {
    this.child.stdin.write(frame({ ...call, kind: "result", body }))
  }

  async start() {
    const result = await this.rpc("hello", hello, null)
    assert.deepEqual(result, { workerId: "worker", piVersion: "1.10.0" })
    return this
  }

  async open(route = scope, conversationId = null) {
    const opened = await this.rpc("open", { config, conversationId }, route)
    assert.equal(opened.conversationId, 1)
    return opened
  }

  async finish(route = scope) {
    const prepared = await this.rpc("prepareClose", null, route)
    assert.equal(prepared.ready, true)
    assert.equal(prepared.wake.active, false)
    await this.rpc("close", { token: prepared.token }, route)
  }

  async shutdown() {
    await this.rpc("shutdown", null, null)
    assert.deepEqual(await this.exited, [0, null])
  }
}

test("wire types match the shared IPC v1 contract", () => {
  const read = path => readFileSync(new URL(path, import.meta.url), "utf8")
  assert.equal(read("../src/ipc-v1.ts"), read("../../../docs/runtime/ipc-v1.ts"))
})

test("split header, batched frames, invalid lengths and incomplete payloads", async t => {
  const dir = directory(t)
  const host = new Host(t, dir)
  const call = { v: 1, id: "h-a", kind: "call", method: "hello", scope: null, body: hello }
  const first = frame(call)
  host.child.stdin.write(first.subarray(0, 2))
  await delay(10)
  host.child.stdin.write(Buffer.concat([first.subarray(2), frame({ ...call, id: "h-b", method: "ping", body: null })]))
  assert.equal((await host.next(m => m.id === "h-a")).body.piVersion, "1.10.0")
  assert.deepEqual((await host.next(m => m.id === "h-b")).body, { ok: true })
  await host.shutdown()
  for (const bad of [[0, 0, 0, 0], [0, 16, 0, 1], [0, 0, 0, 1, 0xff], [0, 0, 0, 4, 0x7b]]) {
    const broken = new Host(t, dir)
    broken.child.stdin.end(Buffer.from(bad))
    assert.equal((await broken.exited)[0], 1)
  }
})

test("explicit provider, credentials, workspace and capability restrictions precede SQLite creation", async t => {
  const root = directory(t)
  const host = await new Host(t, root, { OTHER_KEY: "private-value" }).start()
  const deepseek = { provider: "deepseek", credentialRef: "DEEPSEEK_API_KEY", modelId: "deepseek-flash" }
  for (const override of [{}, deepseek, { ...deepseek, credentialRef: "OTHER_KEY" }, { provider: "unknown" }]) {
    await host.rpc("open", { config: { ...config, ...override }, conversationId: null }, scope, "unauthorized")
  }
  await host.shutdown()
  const enabled = await new Host(t, root, { WTBOT_TEST_FAUX: "1", DEEPSEEK_API_KEY: "synthetic-test" }).start()
  for (const override of [{ workspaceId: "untrusted" }, { tools: ["read"] }, { extensions: ["shell"] },
    { credentialRef: "OTHER_KEY" }, { modelId: "unknown" }]) {
    await enabled.rpc("open", { config: { ...config, ...override }, conversationId: null }, scope, "unauthorized")
  }
  await enabled.rpc("open", { conversationId: 1, config }, scope, "blocked")
  for (const override of [{ thinking: "unknown" }, { apiKey: "never" }, { avatar: "123456789" }]) {
    await enabled.rpc("open", { config: { ...config, ...override }, conversationId: null }, scope, "invalid")
  }
  await enabled.rpc("open", { conversationId: null, config }, { ...scope, sessionId: "../private" }, "invalid")
  assert.equal(existsSync(join(root, "sessions")), false)
  await enabled.rpc("open", { config: { ...config, ...deepseek }, conversationId: null })
  await enabled.rpc("submit", { ...submit("a"), input: { text, files: [{ fileId: "x", version: "1" }] } },
    scope, "invalid")
  await enabled.finish()
  await enabled.shutdown()
  const sqlite = readFileSync(join(root, "sessions", "s1", "pi.sqlite"))
  assert.equal(sqlite.includes("synthetic-test"), false)
})

test("DeepSeek sends the expected authenticated text request and only returns visible text", async t => {
  const preload = new URL("./deepseek-transport.mjs", import.meta.url)
  const host = await new Host(t, directory(t), { DEEPSEEK_API_KEY: "synthetic-key" }, ["--import", preload.href]).start()
  const deepseek = { ...config, provider: "deepseek", modelId: "deepseek-flash", credentialRef: "DEEPSEEK_API_KEY" }
  await host.rpc("open", { config: deepseek, conversationId: null })
  let version = 1
  for (const workId of ["short", "high", "default", "oversized"]) {
    const configured = workId === "high" || workId === "default"
    const next = configured ? { ...deepseek, version: ++version, thinking: workId, instructions: "新提示-" + workId,
      displayName: "测试", avatar: "书" } : deepseek
    await host.rpc("submit", { ...submit(workId, workId), config: next })
    host.reply(await host.fromWorker("permit"), { granted: true, permitId: workId })
    host.reply(await host.fromWorker("release"))
    const result = await host.fromWorker("settled")
    if (configured) {
      assert.deepEqual(result.body.output, { kind: "inline", text: "可见正文",
        usage: { input: 7, output: 3, cacheRead: 5, cacheWrite: 0, totalTokens: 15 } })
    } else if (workId === "short") {
      assert.deepEqual(result.body.output, { kind: "inline", text: "可见正文" })
    } else {
      assert.equal(result.body.status, "unanswered")
      assert.equal(result.body.reason, "output_too_large")
    }
    host.reply(result)
  }
  await host.finish()
  await host.shutdown()
})

test("only the server-selected Pi endpoint receives a request and its key stays out of storage", async t => {
  const root = directory(t)
  const file = join(root, "models.json")
  const selected = { ...config, provider: "pi:测试集群", modelId: "test-model", credentialRef: "PI_MODEL" }
  const model = { id: "test-model", reasoning: true, input: ["text", "image"], maxTokens: 384000, contextWindow: 1000000 }
  const source = { api: "openai-completions", apiKey: "synthetic-key", models: [model],
    baseUrl: "https://inference.example.invalid/api/v1/" }
  const preload = new URL("./deepseek-transport.mjs", import.meta.url)
  const host = await new Host(t, root, {
    WTBOT_PI_MODEL: "测试集群/test-model", WTBOT_PI_MODELS_FILE: file, DEEPSEEK_API_KEY: "not-selected",
  }, ["--import", preload.href]).start()
  const open = (config, error) => host.rpc("open", { config, conversationId: null }, scope, error)
  for (const bad of [{ apiKey: "!command" }, { apiKey: "KEY_FROM_ENV" }, { baseUrl: "http://example.invalid" },
    { api: "unsupported" }, { models: [model, model] }, { headers: { "X-Custom": "value" } }]) {
    writeFileSync(file, JSON.stringify({ providers: { 测试集群: { ...source, ...bad } } }))
    await open(selected, "unauthorized")
  }
  writeFileSync(file, JSON.stringify({ providers: { 测试集群: source, 另一集群: source } }))
  for (const bad of [{ modelId: "unknown" }, { provider: "pi:另一集群" }, { credentialRef: "DEEPSEEK_API_KEY" }]) {
    await open({ ...selected, ...bad }, "unauthorized")
  }
  assert.equal(existsSync(join(root, "sessions")), false)
  await open(selected)
  await host.rpc("submit", { ...submit("pi-model"), config: selected })
  host.reply(await host.fromWorker("permit"), { granted: true, permitId: "slot" })
  host.reply(await host.fromWorker("release"))
  const result = await host.fromWorker("settled")
  assert.deepEqual(result.body.output, { kind: "inline", text: "可见正文" })
  host.reply(result)
  await host.finish()
  await host.shutdown()
  assert.equal(readFileSync(join(root, "sessions", "s1", "pi.sqlite")).includes("synthetic-key"), false)
})

test("stop completes while a permit is outstanding and returns a late grant exactly once", async t => {
  const host = await new Host(t, directory(t)).start()
  await host.open()
  await host.rpc("submit", submit("delayed"))
  const permit = await host.fromWorker("permit")
  assert.equal((await host.rpc("stop", { workId: "delayed" })).outcome, "stopping")
  const settled = await host.fromWorker("settled")
  assert.equal(settled.body.reason, "aborted")
  host.reply(settled)
  assert.deepEqual(await host.rpc("prepareClose", null), { ready: false })
  host.reply(permit, { granted: true, permitId: "late" })
  const release = await host.fromWorker("release")
  assert.deepEqual(release.body, { permitId: "late" })
  host.reply(release)
  await host.finish()
  assert.equal(host.messages.some(m => m.kind === "call"), false)
  await host.shutdown()
})

test("stream, retry permit, hold settlement ACK, reopen and deduplicate durable results", async t => {
  const root = directory(t)
  const host = await new Host(t, root).start()
  await host.open()
  const workId = "w1"
  const initial = await host.rpc("submit", submit(workId))
  assert.equal(initial.status, "placed")
  await host.rpc("watch", { workId, enabled: true })
  await host.rpc("watch", { workId, enabled: true })
  const denied = await host.fromWorker("permit")
  assert.equal(denied.body.resource, "model")
  assert.equal(denied.body.workId, workId)
  assert.equal((await host.rpc("inspect", { workId })).busy, true)
  await host.rpc("submit", submit("w2"), scope, "busy")
  assert.deepEqual(await host.rpc("submit", submit(workId)), initial)
  host.reply(denied, { granted: false, retryAfterMs: 30 })
  const permit = await host.fromWorker("permit")
  assert.equal(permit.body.attemptId, denied.body.attemptId)
  host.reply(permit, { granted: true, permitId: "p1" })
  const progress = await host.next(m => m.event === "progress")
  assert.equal(progress.body.workId, workId)
  assert.ok(("收到：" + text).startsWith(progress.body.text))
  await host.rpc("watch", { workId, enabled: false })
  const release = await host.fromWorker("release")
  assert.deepEqual(release.body, { permitId: "p1" })
  host.reply(release)
  const settled = await host.fromWorker("settled")
  const expected = {
    status: "done", submissionId: initial.submissionId, answerId: settled.body.answerId,
    output: { kind: "inline", text: "收到：" + text }, stopReason: "stop",
  }
  assert.deepEqual(settled.body, { ...expected, workId })
  assert.deepEqual(await host.rpc("prepareClose", null), { ready: false })
  assert.deepEqual(await host.rpc("ping", null, null), { ok: true })
  host.reply(settled)
  const staged = await host.rpc("prepareClose", null)
  assert.equal(staged.ready, true)
  await host.rpc("close", { token: "wrong" }, scope, "conflict")
  await host.rpc("close", { token: staged.token }, scope, "conflict")
  assert.deepEqual(await host.rpc("submit", submit(workId)), expected)
  await host.finish()
  await host.rpc("inspect", { workId }, scope, "stale_epoch")
  await host.rpc("open", { conversationId: 1, config }, scope, "stale_epoch")
  await host.shutdown()

  const restarted = await new Host(t, root).start()
  const next = { ...scope, epoch: 2 }
  await restarted.rpc("open", { config: { ...config, botId: "wrong" }, conversationId: 1 }, next, "blocked")
  await restarted.open(next, 1)
  assert.deepEqual((await restarted.rpc("inspect", { workId }, next)).submission, expected)
  assert.deepEqual(await restarted.rpc("submit", submit(workId), next), expected)
  await restarted.rpc("submit", submit(workId, "changed"), next, "conflict")
  await restarted.rpc("resume", null, next)
  await restarted.finish(next)
  assert.equal(restarted.messages.some(m => m.kind === "call"), false)
  await restarted.shutdown()
})

test("ordered stop, independent sessions and per-process storage cap", async t => {
  const host = await new Host(t, directory(t)).start()
  const routes = [1, 2, 3, 4].map(i => ({ sessionId: "s" + i, epoch: 1 }))
  await Promise.all(routes.map(route => host.open(route)))
  await host.rpc("open", { config, conversationId: null }, { ...scope, sessionId: "s5" }, "busy")
  await host.rpc("shutdown", null, null, "busy")
  const workId = "same"
  const [first, second] = await Promise.all(routes.slice(0, 2).map(route => host.rpc("submit", submit(workId), route)))
  assert.equal(first.status, "placed")
  assert.equal(second.status, "placed")
  const waiting = await host.fromWorker("permit")
  host.reply(waiting, { granted: false, retryAfterMs: 30_000 })
  const other = await host.fromWorker("permit", routes[1])
  host.reply(other, { granted: true, permitId: "other" })
  assert.equal((await host.rpc("stop", { workId: "wrong" })).outcome, "absent")
  assert.equal((await host.rpc("stop", { workId })).outcome, "stopping")
  const stopped = await host.fromWorker("settled")
  assert.deepEqual(stopped.body, { workId, status: "unanswered", submissionId: first.submissionId, reason: "aborted" })
  host.reply(stopped)
  assert.equal((await host.rpc("stop", { workId })).outcome, "settled")
  host.reply(await host.fromWorker("release", routes[1]))
  const done = await host.fromWorker("settled", routes[1])
  assert.equal(done.body.status, "done")
  host.reply(done)
  for (const route of routes) await host.finish(route)
  await host.shutdown()
})

test("repeated close releases every SQLite file before replying", {
  skip: process.platform !== "linux",
}, async t => {
  const root = directory(t)
  const host = await new Host(t, root).start()
  const handles = () => {
    const path = "/proc/" + host.child.pid + "/fd"
    return readdirSync(path).filter(fd => {
      try {
        return readlinkSync(join(path, fd)).startsWith(join(root, "sessions"))
      } catch (error) {
        if (error.code === "ENOENT") return false
        throw error
      }
    }).length
  }
  for (let epoch = 1; epoch <= 8; epoch++) {
    const routes = [1, 2, 3, 4].map(i => ({ sessionId: "s" + i, epoch }))
    // Round two also exercises recovery when the host lost the original root ACK.
    await Promise.all(routes.map(route => host.open(route, epoch <= 2 ? null : 1)))
    assert.ok(handles() >= 4)
    await Promise.all(routes.map(route => host.finish(route)))
    assert.equal(handles(), 0)
  }
  await host.shutdown()
})

test("process loss recovers placed submission only after inspection and explicit resume", async t => {
  const root = directory(t)
  const host = await new Host(t, root).start()
  await host.open()
  const workId = "w1"
  const accepted = await host.rpc("submit", submit(workId))
  await host.fromWorker("permit")
  await host.kill()
  const worker = await new Host(t, root).start()
  const route = { sessionId: "s1", epoch: 2 }
  await worker.open(route, 1)
  await worker.rpc("resume", null, route, "blocked")
  const state = await worker.rpc("inspect", { workId }, route)
  assert.deepEqual(state.submission, accepted)
  assert.equal(state.busy, true)
  assert.equal(worker.messages.some(m => m.kind === "call"), false)
  await worker.rpc("resume", null, route)
  await worker.rpc("resume", null, route)
  const wake = await worker.next(m => m.event === "wake" && m.body.atMs || m.method === "permit")
  if (wake.event) {
    await delay(Math.max(0, wake.body.atMs - Date.now()) + 20)
    await worker.rpc("resume", null, route)
  }
  const permit = wake.event ? await worker.fromWorker("permit", route) : wake
  worker.reply(permit, { granted: true, permitId: "again" })
  worker.reply(await worker.fromWorker("release", route))
  const settled = await worker.fromWorker("settled", route)
  assert.equal(settled.body.submissionId, accepted.submissionId)
  assert.equal(settled.body.status, "done")
  worker.reply(settled)
  await worker.finish(route)
  assert.equal(worker.messages.some(m => m.kind === "call"), false)
  await worker.shutdown()
})

test("recover a completed answer without credentials, but reject new generation", async t => {
  const root = directory(t)
  const preload = new URL("./deepseek-transport.mjs", import.meta.url)
  const host = await new Host(t, root, { DEEPSEEK_API_KEY: "synthetic-key" }, ["--import", preload.href]).start()
  const model = { ...config, provider: "deepseek", modelId: "deepseek-flash", credentialRef: "DEEPSEEK_API_KEY" }
  await host.rpc("open", { config: model, conversationId: null })
  const input = { ...submit("short", "short"), config: model }
  await host.rpc("submit", input)
  host.reply(await host.fromWorker("permit"), { granted: true, permitId: "short" })
  host.reply(await host.fromWorker("release"))
  const settled = await host.fromWorker("settled")
  assert.equal(settled.body.status, "done")
  await host.kill()
  const restart = await new Host(t, root, {}).start()
  const next = { ...scope, epoch: 2 }
  await restart.rpc("open", { config: model, conversationId: 1 }, next)
  const { submission } = await restart.rpc("inspect", { workId: "short" }, next)
  assert.equal(submission.output.text, "可见正文")
  assert.deepEqual(await restart.rpc("submit", input, next), submission)
  await restart.rpc("submit", { ...input, workId: "new" }, next, "unauthorized")
  assert.equal(restart.messages.some(m => m.method === "permit"), false)
  await restart.finish(next)
  await restart.shutdown()
})

test("isolate a blocked recovery without interrupting another chat or losing the original work", async t => {
  const root = directory(t)
  const first = await new Host(t, root).start()
  await first.open()
  const accepted = await first.rpc("submit", submit("held"))
  await first.fromWorker("permit")
  await first.kill()
  const host = await new Host(t, root).start()
  const broken = { ...scope, epoch: 2 }
  const healthy = { sessionId: "healthy", epoch: 1 }
  await host.open(broken, 1)
  await host.open(healthy)
  await host.rpc("submit", submit("other", "ok"), healthy)
  const permit = await host.fromWorker("permit", healthy)
  await host.rpc("resume", null, broken, "blocked")
  await host.rpc("isolate", null, broken)
  host.reply(permit, { granted: true, permitId: "go" })
  host.reply(await host.fromWorker("release", healthy))
  const result = await host.fromWorker("settled", healthy)
  assert.equal(result.body.status, "done")
  host.reply(result)
  await host.finish(healthy)
  const repaired = { ...scope, epoch: 3 }
  await host.open(repaired, 1)
  assert.deepEqual((await host.rpc("inspect", { workId: "held" }, repaired)).submission, accepted)
  await host.rpc("isolate", null, repaired)
  await host.shutdown()
})

test("a missing key cannot resume a pending submission or acquire a permit", async t => {
  const root = directory(t)
  const preload = new URL("./deepseek-transport.mjs", import.meta.url)
  const host = await new Host(t, root, { DEEPSEEK_API_KEY: "synthetic-key" }, ["--import", preload.href]).start()
  const model = { ...config, provider: "deepseek", modelId: "deepseek-flash", credentialRef: "DEEPSEEK_API_KEY" }
  await host.rpc("open", { config: model, conversationId: null })
  const accepted = await host.rpc("submit", { ...submit("waiting"), config: model })
  await host.fromWorker("permit")
  await host.kill()
  const restart = await new Host(t, root, {}).start()
  const next = { ...scope, epoch: 2 }
  await restart.rpc("open", { config: model, conversationId: 1 }, next)
  assert.deepEqual((await restart.rpc("inspect", { workId: "waiting" }, next)).submission, accepted)
  await restart.rpc("resume", null, next, "unauthorized")
  await restart.rpc("isolate", null, next)
  assert.equal(restart.messages.some(m => m.method === "permit"), false)
  await restart.shutdown()
})

test("a rejected conflicting settlement allows the host to isolate the session", async t => {
  const host = await new Host(t, directory(t)).start()
  await host.open()
  await host.rpc("submit", submit("conflict", "test"))
  host.reply(await host.fromWorker("permit"), { granted: true, permitId: "test" })
  host.reply(await host.fromWorker("release"))
  const { body, ...call } = await host.fromWorker("settled")
  assert.equal(body.status, "done")
  host.child.stdin.write(frame({ ...call, kind: "error", code: "conflict" }))
  await host.rpc("isolate", null)
  await host.rpc("ping", null, null)
  await host.shutdown()
})

test("Pi handles OpenAI login for generation without copying tokens to the conversation", { skip: process.platform === "win32" }, async t => {
  const root = directory(t)
  const { serviceId } = await import("../dist/library.js")
  writeFileSync(join(root, "pi"), `#!/bin/sh
[ "$*" = "auth print-bearer-token --provider openai" ] || exit 3
[ -z "$DEEPSEEK_API_KEY" ] || exit 4
echo fake-oauth-token
`, { mode: 0o700 })
  const provider = {
    name: "Example", auth: "pi-openai", api: "openai-responses", baseUrl: "https://api.openai.com/v1",
    apiKey: "", headers: {}, timeoutMs: 5000,
    models: [{ id: "example", name: "Example", input: ["text"], contextWindow: 131072, maxTokens: 16384,
      enabled: true, reasoning: true, thinkingLevelMap: { high: "high" } }],
  }
  provider.id = serviceId(provider)
  const selected = { ...config, provider: provider.id, modelId: "example", credentialRef: "MODEL_LIBRARY", thinking: "high" }
  writeFileSync(join(root, "model-library.bin"), JSON.stringify({ revision: "", providers: [provider] }), { mode: 0o600 })
  const host = await new Host(t, root, { HOME: root, PATH: root, DEEPSEEK_API_KEY: "not-selected" },
    ["--import", new URL("./openai-transport.mjs", import.meta.url).href]).start()
  await host.rpc("open", { config: selected, conversationId: null })
  await host.rpc("submit", { ...submit("oauth"), config: selected })
  host.reply(await host.fromWorker("permit"), { granted: true, permitId: "slot" })
  host.reply(await host.fromWorker("release"))
  const result = await host.fromWorker("settled")
  assert.deepEqual(result.body.output, { kind: "inline", text: "hello" })
  host.reply(result)
  await host.finish()
  await host.shutdown()
  assert.equal(readFileSync(join(root, "sessions", "s1", "pi.sqlite")).includes("fake-oauth-token"), false)
})
