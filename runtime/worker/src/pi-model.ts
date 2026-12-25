import { readFileSync, statSync } from "node:fs"
import { isAbsolute } from "node:path"
import { openAICompletionsApi } from "@earendil-works/pi-ai/api/openai-completions.lazy"
import { createProvider, type Provider } from "@earendil-works/pi-ai/models"
import { ensure, Fault, type Config } from "./protocol.js"

function record(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === "object" && !Array.isArray(value)
}

function limit(value: unknown, fallback: number) {
  if (value === undefined) return fallback
  ensure(typeof value === "number" && Number.isSafeInteger(value) && value > 0)
  return value
}

// Only parse the selected provider's HTTPS chat endpoint and a literal API key.
// Pi command substitutions, extra headers and executable extensions are not supported.
function readSelection(name: string, id: string) {
  if (process.env.WTBOT_CHAT_URL) {
    const url = new URL(process.env.WTBOT_CHAT_URL)
    const apiKey = process.env.WTBOT_CHAT_KEY
    ensure(url.protocol === "https:" && !url.username && !url.password && !url.search && !url.hash)
    ensure(apiKey && /^[!-~]{1,8192}$/.test(apiKey))
    return {
      baseUrl: url.href.replace(/\/+$/, ""), apiKey, reasoning: false,
      contextWindow: 131072, maxTokens: 16384,
    }
  }
  const path = process.env.WTBOT_PI_MODELS_FILE
  ensure(path && isAbsolute(path))
  const stat = statSync(path)
  ensure(stat.isFile() && stat.size <= 2 * 1024 * 1024)
  const root: unknown = JSON.parse(readFileSync(path, "utf8"))
  ensure(record(root) && record(root.providers) && Object.hasOwn(root.providers, name))
  const source = root.providers[name]
  ensure(record(source) && Array.isArray(source.models) && typeof source.baseUrl === "string")
  const entries = source.models.filter((m: unknown) => record(m) && m.id === id)
  const model: unknown = entries[0]
  ensure(entries.length === 1 && record(model))
  ensure((model.api ?? source.api) === "openai-completions")
  ensure(!source.headers && !model.headers && !source.compat && !model.compat && !model.baseUrl)
  const url = new URL(source.baseUrl)
  ensure(url.protocol === "https:" && !url.username && !url.password && !url.search && !url.hash)
  const apiKey = source.apiKey
  ensure(typeof apiKey === "string" && apiKey.length > 0 && apiKey.length <= 8192 &&
    !apiKey.startsWith("!") && !/\s/.test(apiKey) && !/^[A-Z_][A-Z_0-9]*$/.test(apiKey))
  ensure(model.input === undefined || (Array.isArray(model.input) && model.input.includes("text")))
  const levels = model.thinkingLevelMap
  ensure(levels === undefined || (record(levels) &&
    Object.values(levels).every(v => v === null || typeof v === "string")))
  return {
    baseUrl: url.href.replace(/\/$/, ""), apiKey,
    reasoning: model.reasoning === true, thinkingLevelMap: levels as Record<string, string | null> | undefined,
    contextWindow: limit(model.contextWindow, 131072), maxTokens: limit(model.maxTokens, 16384),
  }
}

let selected: Provider | undefined

export function piProvider(config: Config): Provider {
  const name = config.provider.slice("pi:".length)
  ensure(config.credentialRef === "PI_MODEL" && name && !name.includes("/") &&
    process.env.WTBOT_PI_MODEL === name + "/" + config.modelId, "unauthorized")
  if (selected) return selected
  try {
    const { baseUrl, apiKey, ...limits } = readSelection(name, config.modelId)
    selected = createProvider<"openai-completions">({
      id: config.provider, name, baseUrl,
      auth: { apiKey: { name: "Pi model", async resolve() { return { auth: { apiKey } } } } },
      models: [{
        id: config.modelId, name: config.modelId, provider: config.provider, baseUrl,
        api: "openai-completions", input: ["text"], ...limits,
        cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      }],
      api: openAICompletionsApi(),
    })
    return selected
  } catch {
    // Parse errors may include snippets of a credential-bearing file.
    throw new Fault("unauthorized")
  }
}
