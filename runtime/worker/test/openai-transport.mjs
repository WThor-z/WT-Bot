// Synthetic Responses stream for an isolated worker. No network or user account.
import assert from "node:assert/strict"
globalThis.fetch = async (url, init) => {
  assert.equal(String(url), "https://api.openai.com/v1/responses")
  assert.equal(init.redirect, "error")
  assert.equal(new Headers(init.headers).get("authorization"), "Bearer fake-oauth-token")
  const body = JSON.parse(init.body)
  assert.equal(body.model, "example")
  assert.equal(body.reasoning.effort, "high")
  assert.equal(body.max_output_tokens, undefined)
  assert.equal(body.temperature, undefined)
  const item = {
    type: "message",
    id: "msg_1",
    role: "assistant",
    content: [{ type: "output_text", text: "hello" }],
  }
  const events = [
    { type: "response.output_item.done", output_index: 0, item },
    { type: "response.completed", response: { id: "r", status: "completed", output: [item] } },
  ]
  return new Response(events.map((e) => "data: " + JSON.stringify(e) + "\n\n").join(""), {
    headers: { "content-type": "text/event-stream" },
  })
}
