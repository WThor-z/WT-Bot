// A short-lived loopback editor, separate from the chat daemon. No secrets in
// query strings, files under the web root, or replies to the browser.
import { openAIBase, openAICatalog } from "./pi-openai.js"
import { createServer } from "node:http"
import { randomBytes } from "node:crypto"
import { readFileSync, realpathSync } from "node:fs"
import { spawn } from "node:child_process"
import { pathToFileURL } from "node:url"
import {
  Invalid,
  serviceId,
  store,
  validate,
  validateService,
  type Library,
  type Service,
} from "./library.js"

const limit = 2 * 1024 * 1024
function publicView(library: Library) {
  return {
    revision: library.revision,
    providers: library.providers.map(({ apiKey, headers, ...p }) => ({
      ...p,
      hasHeaders: Object.keys(headers).length > 0,
    })),
  }
}
function merge(data: Service & { hasHeaders?: boolean }, old: Library): Service {
  const { hasHeaders, ...p } = data
  const id = serviceId(p)
  const before = old.providers.find(
    (s) => s.id === id && s.api === p.api && s.baseUrl === p.baseUrl && s.name === p.name,
  )
  // An edited destination can never inherit another endpoint's credentials.
  const service = {
    ...p,
    id,
    apiKey: p.apiKey || before?.apiKey || "",
    headers: p.headers ?? before?.headers ?? {},
  }
  validateService(service)
  return service
}
export async function discover(p: Service) {
  if (p.auth) throw new Invalid("请通过「导入 OpenAI」读取 Pi 的本地目录。")
  const anthropic = p.api === "anthropic-messages"
  const headers = new Headers(p.headers)
  if (anthropic) {
    headers.set("x-api-key", p.apiKey)
    headers.set("anthropic-version", "2023-06-01")
  } else headers.set("Authorization", "Bearer " + p.apiKey)
  const url = p.baseUrl.replace(/\/+$/, "") + (anthropic ? "/v1/models" : "/models")
  const response = await fetch(url, { headers, redirect: "error", signal: AbortSignal.timeout(12000) })
  if (!response.ok || !response.body)
    throw new Invalid("读取列表失败（HTTP " + response.status + "），可手动添加。")
  const chunks: Uint8Array[] = []
  let bytes = 0
  for await (const chunk of response.body) {
    bytes += chunk.length
    if (bytes > limit) throw new Invalid("模型列表超过 2 MiB，请手动添加。")
    chunks.push(chunk)
  }
  const data = JSON.parse(Buffer.concat(chunks).toString()).data
  if (!Array.isArray(data)) throw new Invalid("服务未返回模型列表，请手动添加。")
  return data
    .map((m) => m?.id)
    .filter((x) => typeof x === "string" && x.length && x.length <= 256 && !/\s/.test(x))
    .slice(0, 4096)
}

export async function startEditor(exe: string, dir = "") {
  const staticFiles = new Map(
    ["index.html", "editor.js", "style.css"].map((name) => [
      name === "index.html" ? "/" : "/" + name,
      readFileSync(new URL("../editor/" + name, import.meta.url)),
    ]),
  )
  const token = randomBytes(32).toString("hex")
  let origin = "",
    busy = false
  const expire = setTimeout(
    () => {
      server.close()
      server.closeAllConnections()
    },
    15 * 60 * 1000,
  )
  const server = createServer({ requestTimeout: 15000, headersTimeout: 10000 }, async (req, res) => {
    res.setHeader("Cache-Control", "no-store")
    res.setHeader("Referrer-Policy", "no-referrer")
    res.setHeader("X-Content-Type-Options", "nosniff")
    res.setHeader(
      "Content-Security-Policy",
      "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
    )
    const end = (status: number, data: unknown) => {
      res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" })
      res.end(JSON.stringify(data))
    }
    if ("http://" + req.headers.host !== origin) return end(403, null)
    const route = req.url ?? ""
    if (req.method === "GET" && staticFiles.has(route)) {
      res.setHeader(
        "Content-Type",
        (route === "/" ? "text/html" : route.endsWith(".js") ? "text/javascript" : "text/css") +
          "; charset=utf-8",
      )
      res.end(staticFiles.get(route))
      return
    }
    if (
      req.method !== "POST" ||
      req.headers.origin !== origin ||
      req.headers["x-wtbot"] !== token ||
      req.headers["content-type"] !== "application/json"
    )
      return end(403, { error: "设置页已过期，请从桌面重新打开。" })
    if (busy) return end(409, { error: "上次操作还没结束。" })
    busy = true
    try {
      expire.refresh()
      const chunks: Buffer[] = []
      let bytes = 0
      for await (const chunk of req) {
        bytes += chunk.length
        if (bytes > limit) throw new Invalid("设置超过 2 MiB。")
        chunks.push(chunk)
      }
      const payload = JSON.parse(Buffer.concat(chunks).toString())
      if (route === "/close") {
        end(200, {})
        server.close()
        return
      }
      const old: Library = store(exe, dir, "read")
      validate(old)
      if (route === "/pi-openai") {
        let models
        try {
          models = await openAICatalog()
        } catch {
          throw new Invalid("请确认本机已安装支持 pi auth 的 Pi，并运行 pi auth login openai 登录后重试。")
        }
        if (!models.length) throw new Invalid("Pi 目录里没有可用的 OpenAI 聊天模型。")
        const provider = merge(
          {
            name: "OpenAI · Pi",
            id: "",
            api: "openai-responses",
            auth: "pi-openai",
            baseUrl: openAIBase,
            apiKey: "",
            headers: {},
            timeoutMs: 120000,
            models,
          },
          old,
        )
        return end(200, publicView({ revision: old.revision, providers: [provider] }).providers[0])
      }
      if (route === "/list") return end(200, { ids: await discover(merge(payload, old)) })
      if (route === "/load") return end(200, { ...publicView(old), bots: store(exe, dir, "bots") })
      if (route !== "/save" && route !== "/check") return end(404, null)
      const next: Library = {
        revision: payload.revision,
        providers: payload.providers.map((p: Service) => merge(p, old)),
      }
      validate(next)
      if (route === "/check") return end(200, { ok: true })
      const saved = store(exe, dir, "write", next)
      end(200, { ...publicView(saved), bots: store(exe, dir, "bots") })
    } catch (e) {
      end(400, { error: e instanceof Invalid ? e.message : "操作未完成，请检查设置或网络。" })
    } finally {
      busy = false
    }
  })
  server.maxConnections = 12
  server.on("close", () => clearTimeout(expire))
  await new Promise<void>((resolve, reject) => server.once("error", reject).listen(0, "127.0.0.1", resolve))
  const addr = server.address()
  if (!addr || typeof addr === "string") throw new Error()
  origin = "http://127.0.0.1:" + addr.port
  return { server, origin, token }
}
if (process.argv[1] && import.meta.url === pathToFileURL(realpathSync(process.argv[1])).href) {
  const { origin, token, server } = await startEditor(process.argv[2]!, process.argv[3])
  const url = origin + "/#" + token
  const win = process.platform === "win32"
  const opener = spawn(
    win ? "rundll32.exe" : "xdg-open",
    win ? ["url.dll,FileProtocolHandler", url] : [url],
    { stdio: "ignore", windowsHide: true },
  )
  opener.on("error", () => server.close())
  opener.on("exit", (code) => {
    if (code) server.close()
  })
}
