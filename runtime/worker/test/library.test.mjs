import assert from "node:assert/strict"
import test from "node:test"
import { buildProvider, serviceId, validateService } from "../dist/library.js"
import { discover } from "../dist/editor.js"

for (const api of ["openai-responses", "anthropic-messages"]) {
  test(api + " uses the selected endpoint, headers and model limits", async (t) => {
    const anthropic = api === "anthropic-messages"
    const m = {
      name: "Sample",
      id: "sample",
      enabled: true,
      input: ["text"],
      reasoning: false,
      thinkingLevelMap: {},
      contextWindow: 262144,
      maxTokens: 32768,
      output: 1234,
      samplingParams: { temperature: 0.2 },
    }
    const s = {
      name: "Test",
      baseUrl: "https://test.invalid" + (anthropic ? "" : "/v1"),
      api,
      headers: { "X-Test": "value" },
      apiKey: "synthetic-key",
      models: [m],
      timeoutMs: 3000,
    }
    s.id = serviceId(s)
    validateService(s)
    const calls = []
    t.mock.method(globalThis, "fetch", async (url, init) => {
      calls.push({
        url: String(url),
        headers: new Headers(init.headers),
        body: init.body && JSON.parse(init.body),
        redirect: init.redirect,
      })
      return init.body
        ? Response.json({ error: { message: "test" } }, { status: 400 })
        : Response.json({ data: [{ id: "sample" }, { id: "invalid id" }] })
    })
    assert.deepEqual(await discover(s), ["sample"])
    const provider = buildProvider({ s, m })
    const model = provider.getModels()[0]
    await provider
      .streamSimple(
        model,
        { messages: [{ role: "user", content: "hello", timestamp: 0 }] },
        { apiKey: s.apiKey, maxRetries: 0 },
      )
      .result()
    assert.equal(calls.length, 2)
    for (const { headers, redirect } of calls) {
      assert.equal(
        headers.get(anthropic ? "x-api-key" : "authorization"),
        anthropic ? s.apiKey : "Bearer " + s.apiKey,
      )
      assert.equal(headers.get("x-test"), "value")
      assert.equal(redirect, "error")
    }
    assert.equal(calls[0].url, "https://test.invalid/v1/models")
    assert.equal(calls[1].url, "https://test.invalid/v1/" + (anthropic ? "messages?beta=true" : "responses"))
    const { body } = calls[1]
    assert.equal(body.model, m.id)
    assert.equal(body.temperature, 0.2)
    assert.equal(body[anthropic ? "max_tokens" : "max_output_tokens"], 1234)
    assert.throws(() => validateService({ ...s, headers: { Authorization: "bad" } }))
  })
}

test("OpenAI OAuth cannot be redirected, mixed with a key, or used in discovery", async () => {
  const service = {
    name: "Example",
    auth: "pi-openai",
    api: "openai-responses",
    baseUrl: "https://api.openai.com/v1",
    apiKey: "",
    headers: {},
    timeoutMs: 5000,
    models: [],
  }
  service.id = serviceId(service)
  validateService(service)
  assert.notEqual(service.id, serviceId({ ...service, auth: undefined }))
  await assert.rejects(discover(service))
  for (const patch of [
    { apiKey: "other" },
    { headers: { project: "other" } },
    { auth: "other" },
    { baseUrl: "https://example.invalid/v1" },
    { api: "openai-completions" },
  ]) {
    const invalid = { ...service, ...patch }
    assert.throws(() => validateService({ ...invalid, id: serviceId(invalid) }))
  }
})

test(
  "Pi OpenAI preview only checks login and projects chat fields",
  { skip: process.platform === "win32" },
  async (t) => {
    const { mkdirSync, mkdtempSync, rmSync, writeFileSync } = await import("node:fs")
    const { tmpdir } = await import("node:os")
    const { join } = await import("node:path")
    const { openAICatalog, openAIBearer } = await import("../dist/pi-openai.js")
    const root = mkdtempSync(join(tmpdir(), "wt-pi-"))
    const old = process.env
    t.after(() => {
      process.env = old
      rmSync(root, { recursive: true, force: true })
    })
    process.env = { PATH: root, HOME: root }
    const agent = join(root, ".pi", "agent")
    mkdirSync(agent, { recursive: true })
    writeFileSync(
      join(root, "pi"),
      `#!/bin/sh
[ "$*" = "auth check --provider openai --no-refresh --json" ] || { echo secret >&2; exit 1; }
echo '{"provider":"openai","status":"ready","authType":"oauth"}'
`,
      { mode: 0o700 },
    )
    const item = {
      id: "example",
      name: "Demo",
      api: "openai-responses",
      provider: "openai",
      baseUrl: "https://api.openai.com/v1",
      type: "chat",
      apiKey: "secret",
      headers: { other: "secret" },
      input: ["text"],
      reasoning: true,
      thinkingLevelMap: { high: "high" },
      contextWindow: 131072,
      maxTokens: 16384,
      cost: { input: 1, tiers: ["secret"] },
    }
    const models = [
      item,
      item,
      { ...item, id: "bad", type: "classifier" },
      { ...item, id: "wrong", baseUrl: "https://example.invalid" },
    ]
    writeFileSync(join(agent, "models-store.json"), JSON.stringify({ openai: { models } }))
    const list = await openAICatalog()
    assert.deepEqual(
      list.map((m) => m.id),
      ["example"],
    )
    assert.equal(JSON.stringify(list).includes("secret"), false)
    assert.deepEqual(list[0].thinkingLevelMap, { high: "high" })
    await assert.rejects(openAIBearer(new AbortController().signal), { message: "unauthorized" })
  },
)
