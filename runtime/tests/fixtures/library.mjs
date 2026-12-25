// Real loopback editor and Rust model store, without starting a browser.
import assert from "node:assert/strict"
import { startEditor } from "../../worker/dist/editor.js"
const [exe, dir, action] = process.argv.slice(2)
const { server, origin, token } = await startEditor(exe, dir)
async function rpc(method, payload = {}, status = 200, access = token) {
  const r = await fetch(origin + "/" + method, {
    method: "POST",
    headers: { "content-type": "application/json", origin, "x-wtbot": access },
    body: JSON.stringify(payload),
  })
  const text = await r.text()
  assert(!text.includes("synthetic-"))
  const result = JSON.parse(text)
  assert.equal(r.status, status, result.error)
  return result
}
const providers = ["one", "two"].map((name) => ({
  name,
  baseUrl: "https://" + name + ".example.invalid/v1",
  apiKey: "synthetic-" + name,
  api: "openai-completions",
  headers: { "X-Example": "synthetic-header" },
  timeoutMs: 12000,
  models: ["chat", "disabled", "fast"].map((id) => ({
    id,
    name: id,
    input: ["text"],
    enabled: id !== "disabled",
    contextWindow: 131072,
    maxTokens: 16384,
    output: 4096,
    reasoning: true,
    thinking: "high",
    thinkingLevelMap: { off: "off", high: "high", medium: null },
    samplingParams: { temperature: 0.5, top_p: 0.7 },
    samplingParamsByThinkingLevel: { high: { temperature: 0.1, top_p: 0.9 } },
    compat: { maxTokensField: "max_tokens", supportsReasoningEffort: true, thinkingFormat: "openai" },
    overrides: [{ botId: "first", samplingParams: { temperature: 0 }, output: 1234 }],
  })),
}))
try {
  await rpc("load", {}, 403, "bad")
  const initial = await rpc("load")
  if (action === "setup") {
    assert.equal(initial.providers.length, 0)
    const body = { revision: "", providers }
    const saved = await rpc("save", body)
    assert.equal(saved.providers.length, 2)
    assert.equal(saved.providers[0].apiKey, undefined)
    assert.equal(saved.providers[0].headers, undefined)
    await rpc("save", body, 400)
    saved.providers[0].baseUrl = "https://other.example.invalid/v1"
    await rpc("check", saved, 400)
    providers[0].models[0].samplingParams.messages = 42
    await rpc("check", body, 400)
  } else {
    assert.equal(initial.bots.length, 3)
    const { revision, providers } = initial
    providers[0].models[0].enabled = false
    await rpc("save", { revision, providers }, 400)
    providers[0].models[0].enabled = true
    providers[0].models[0].overrides[0].output = 666
    await rpc("save", { revision, providers })
  }
} finally {
  server.close()
}
