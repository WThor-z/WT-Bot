// Loaded only by the provider integration test via node --import. No network access.
import assert from "node:assert/strict"

globalThis.fetch = async (url, init) => {
  const request = new Request(url, init)
  const custom = !!process.env.WTBOT_CHAT_URL || process.env.WTBOT_PI_MODEL === "测试集群/test-model"
  assert.equal(request.url, custom ? "https://inference.example.invalid/api/v1/chat/completions" :
    "https://api.deepseek.com/chat/completions")
  assert.equal(request.method, "POST")
  assert.equal(request.headers.get("authorization"), "Bearer synthetic-key")
  const body = await request.json()
  assert.equal(body.model, custom ? "test-model" : "deepseek-flash")
  assert.equal(body.stream, true)
  assert.equal(body.tools?.length ?? 0, 0)
  const limit = custom ? body.max_completion_tokens ?? body.max_tokens : body.max_tokens
  assert.ok(limit > 0 && limit <= 16_384)
  // Pi can put an updated system prompt after the latest user message.
  const input = body.messages.findLast(m => m.role === "user").content
  const configured = input === "high" || input === "default"
  if (configured) {
    assert.equal(body.thinking?.type, input === "high" ? "enabled" : "disabled")
    assert.ok(body.messages.some(m => m.role === "system" && JSON.stringify(m.content).includes("新提示-" + input)))
  }
  const oversized = JSON.stringify(input).includes("oversized")
  const content = oversized ? "x".repeat(1 << 20) : "可见正文"
  const chunks = [
    { delta: { role: "assistant", reasoning_content: "不可见" }, finish_reason: null },
    { delta: { content }, finish_reason: null },
    { delta: {}, finish_reason: "stop" },
  ]
  const stream = chunks.map(chunk =>
    "data: " + JSON.stringify({ id: "synthetic", choices: [{ index: 0, ...chunk }] }) + "\n\n"
  ).join("") + (configured ? "data: " + JSON.stringify({ id: "synthetic", choices: [], usage: {
    prompt_tokens: 12, prompt_cache_hit_tokens: 5, completion_tokens: 3, total_tokens: 15,
  } }) + "\n\n" : "") + "data: [DONE]\n\n"
  return new Response(stream, { headers: { "Content-Type": "text/event-stream" } })
}
