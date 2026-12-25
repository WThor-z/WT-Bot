globalThis.fetch = async (url, init) => {
  const req = new Request(url, init)
  const body = await req.json()
  const provider = new URL(req.url).hostname.split(".")[0]
  const content = JSON.stringify({
    provider,
    path: new URL(req.url).pathname,
    keyMatches: req.headers.get("authorization") === "Bearer synthetic-" + provider,
    headerMatches: req.headers.get("x-example") === "synthetic-header",
    model: body.model,
    output: body.max_tokens,
    temp: body.temperature,
    p: body.top_p,
    thinking: body.reasoning_effort,
  })
  const result = JSON.stringify({
    id: "t",
    choices: [{ index: 0, delta: { role: "assistant", content }, finish_reason: "stop" }],
  })
  return new Response("data: " + result + "\n\ndata: [DONE]\n\n", {
    headers: { "content-type": "text/event-stream" },
  })
}
await import("../../worker/dist/index.js")
