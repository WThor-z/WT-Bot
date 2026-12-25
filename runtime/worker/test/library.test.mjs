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
