import { openAIBase, openAIBearer } from "./pi-openai.js"
import { createHash } from "node:crypto"
import { spawnSync } from "node:child_process"
import { lstatSync, readFileSync } from "node:fs"
import type {
  ModelThinkingLevel as Level,
  ThinkingBudgets,
  CacheRetention,
  OpenAICompletionsCompat,
} from "@earendil-works/pi-ai"
import { createProvider, type Provider } from "@earendil-works/pi-ai/models"
import { openAICompletionsApi } from "@earendil-works/pi-ai/api/openai-completions.lazy"
import { openAIResponsesApi } from "@earendil-works/pi-ai/api/openai-responses.lazy"
import { anthropicMessagesApi } from "@earendil-works/pi-ai/api/anthropic-messages.lazy"
import { Fault, type Config } from "./protocol.js"

const adapters = {
  "openai-completions": openAICompletionsApi,
  "openai-responses": openAIResponsesApi,
  "anthropic-messages": anthropicMessagesApi,
}
type Api = keyof typeof adapters
type Sampling = Record<string, number>
type Overrides = { botId: string; output?: number; samplingParams?: Sampling; thinking?: Level }
export type Definition = {
  id: string
  name: string
  enabled: boolean
  input: ("text" | "image")[]
  contextWindow: number
  maxTokens: number
  output?: number
  reasoning: boolean
  thinkingLevelMap: Partial<Record<Level, string | null>>
  thinking?: Level
  thinkingBudgets?: ThinkingBudgets
  samplingParams?: Sampling
  samplingParamsByThinkingLevel?: Partial<Record<Level, Sampling>>
  cacheRetention?: CacheRetention
  compat?: OpenAICompletionsCompat
  cost?: Partial<Record<"input" | "output" | "cacheRead" | "cacheWrite", number>>
  overrides?: Overrides[]
}
export type Service = {
  id: string
  name: string
  api: Api
  baseUrl: string
  apiKey: string
  auth?: "pi-openai"
  headers: Record<string, string>
  timeoutMs: number
  models: Definition[]
}
export type Library = { revision: string; providers: Service[] }
export const levels: Level[] = ["off", "minimal", "low", "medium", "high", "xhigh", "max"]
export class Invalid extends Error {}
function check(test: unknown, message: string): asserts test {
  if (!test) throw new Invalid(message)
}
function fields(value: unknown, keys: string[]) {
  check(
    value &&
      typeof value === "object" &&
      !Array.isArray(value) &&
      Object.keys(value).every((k) => keys.includes(k)),
    "存在未支持的字段，请核对 JSON。",
  )
}
function integer(n: number, max = 10_000_000) {
  return Number.isSafeInteger(n) && n > 0 && n <= max
}
function label(s: string, max: number) {
  return typeof s === "string" && !!s && s.trim() === s && !/[\p{Cc}]/u.test(s) && Buffer.byteLength(s) <= max
}
function sampling(api: Api, params: Sampling) {
  fields(
    params,
    api === "anthropic-messages"
      ? ["temperature"]
      : [
          "temperature",
          "top_p",
          "top_k",
          "min_p",
          "frequency_penalty",
          "presence_penalty",
          "repetition_penalty",
          "seed",
        ],
  )
  for (const [k, n] of Object.entries(params)) {
    check(Number.isFinite(n), "采样参数必须是数字。")
    if (k === "top_p" || k === "min_p") check(n >= 0 && n <= 1, "Top P 和 Min P 必须在 0 到 1 之间。")
    if (k === "top_k") check(integer(n), "Top K 必须是正整数。")
    if (k === "seed") check(Number.isSafeInteger(n), "Seed 必须是整数。")
    if (k === "temperature" || k === "repetition_penalty") check(n >= 0, "温度和重复惩罚不能为负。")
  }
}
function compatibility(api: Api, value: Record<string, unknown>) {
  const enums: Record<string, string[]> = {
    thinkingFormat: [
      "openai",
      "qwen",
      "qwen-chat-template",
      "deepseek",
      "zai",
      "openrouter",
      "chat-template",
      "string-thinking",
      "ant-ling",
      "together",
      "baseten",
    ],
    maxTokensField: ["max_tokens", "max_completion_tokens"],
    thinkingTokenBudgetField: ["thinking_budget", "thinking_budget_tokens", "thinking_token_budget"],
  }
  fields(
    value,
    api === "openai-completions"
      ? [
          ...Object.keys(enums),
          "supportsDeveloperRole",
          "supportsReasoningEffort",
          "supportsStore",
          "supportsUsageInStreaming",
          "supportsFinishReason",
          "supportsThinkingTokenBudget",
          "requiresReasoningContentOnAssistantMessages",
        ]
      : api === "openai-responses"
        ? ["supportsDeveloperRole", "supportsLongCacheRetention", "supportsMaxOutputTokens"]
        : ["supportsTemperature", "supportsLongCacheRetention", "forceAdaptiveThinking"],
  )
  for (const [k, v] of Object.entries(value)) {
    check(
      enums[k] ? typeof v === "string" && enums[k].includes(v) : typeof v === "boolean",
      "请检查协议兼容选项。",
    )
  }
}
function definition(api: Api, m: Definition) {
  fields(m, [
    "id",
    "name",
    "enabled",
    "input",
    "contextWindow",
    "maxTokens",
    "output",
    "reasoning",
    "thinkingLevelMap",
    "thinking",
    "thinkingBudgets",
    "samplingParams",
    "samplingParamsByThinkingLevel",
    "compat",
    "cost",
    "cacheRetention",
    "overrides",
  ])
  check(label(m.id, 256) && !/\s/.test(m.id) && label(m.name, 256), "请填写模型 ID 和名称，最多 256 字节。")
  check(
    typeof m.enabled === "boolean" &&
      typeof m.reasoning === "boolean" &&
      Array.isArray(m.input) &&
      m.input.includes("text") &&
      m.input.every((x) => x === "text" || x === "image"),
    "模型必须支持文字输入。",
  )
  check(
    integer(m.contextWindow) && integer(m.maxTokens, m.contextWindow),
    "上下文和最大输出必须为正整数，输出不能大于窗口。",
  )
  fields(m.thinkingLevelMap, levels)
  check(
    Object.values(m.thinkingLevelMap).every((v) => v === null || label(v, 64)),
    "推理映射只能是字符串或 null。",
  )
  if (m.reasoning) check(Object.values(m.thinkingLevelMap).some(Boolean), "请至少启用一个推理档位。")
  fields(m.thinkingBudgets ?? {}, ["minimal", "low", "medium", "high"])
  check(
    Object.values(m.thinkingBudgets ?? {}).every((n) => integer(n, m.maxTokens)),
    "思考预算必须为正整数且不超过模型最大输出。",
  )
  fields(m.samplingParamsByThinkingLevel ?? {}, levels)
  for (const params of Object.values(m.samplingParamsByThinkingLevel ?? {})) sampling(api, params)
  check(
    m.cacheRetention === undefined || ["none", "short", "long"].includes(m.cacheRetention),
    "缓存选项无效。",
  )
  compatibility(api, m.compat ?? {})
  fields(m.cost ?? {}, ["input", "output", "cacheRead", "cacheWrite"])
  check(
    Object.values(m.cost ?? {}).every((n) => Number.isFinite(n) && n >= 0),
    "价格必须是非负数。",
  )
  const seen = new Set<string>()
  check(
    m.overrides === undefined || (Array.isArray(m.overrides) && m.overrides.length <= 512),
    "Bot 设置过多。",
  )
  for (const item of [m, ...(m.overrides ?? [])]) {
    if (item !== m) {
      fields(item, ["botId", "output", "samplingParams", "thinking"])
      check(
        "botId" in item && label(item.botId, 256) && !seen.has(item.botId),
        "请检查 Bot ID 是否重复或为空。",
      )
      seen.add(item.botId)
    }
    check(
      item.output === undefined || integer(item.output, m.maxTokens),
      "回复上限必须为正整数且不超过模型最大输出。",
    )
    check(
      item.thinking === undefined ||
        (m.reasoning && levels.includes(item.thinking) && !!m.thinkingLevelMap[item.thinking]),
      "默认推理强度必须属于可用档位。",
    )
    sampling(api, item.samplingParams ?? {})
  }
}

export function serviceId(s: Pick<Service, "name" | "baseUrl" | "api" | "auth">) {
  return (
    "wt:" +
    s.name +
    "·" +
    createHash("sha256")
      .update(JSON.stringify(s.auth ? [s.api, s.baseUrl, s.auth] : [s.api, s.baseUrl]))
      .digest("hex")
      .slice(0, 12)
  )
}
export function validateService(s: Service) {
  fields(s, ["name", "id", "auth", "api", "baseUrl", "headers", "apiKey", "timeoutMs", "models"])
  check(
    label(s.name, 96) && Object.hasOwn(adapters, s.api) && s.id === serviceId(s),
    "请核对服务名称和协议。",
  )
  let url: URL
  try {
    url = new URL(s.baseUrl)
  } catch {
    throw new Invalid("Base URL 格式不正确。")
  }
  check(
    label(s.baseUrl, 2048) &&
      url.protocol === "https:" &&
      !url.username &&
      !url.password &&
      !/[?#@\s\\]/.test(s.baseUrl) &&
      !/\/(chat\/completions|responses|messages|models)\/?$/.test(url.pathname),
    "请填写 HTTPS Base URL，去掉接口后缀、认证信息和查询参数。",
  )
  if (s.auth !== undefined) {
    check(
      s.auth === "pi-openai" &&
        s.api === "openai-responses" &&
        s.baseUrl === openAIBase &&
        s.apiKey === "" &&
        s.headers &&
        Object.keys(s.headers).length === 0,
      "Pi 登录只能用于 OpenAI 官方 Responses 接口，不能填写密钥或附加请求头。",
    )
  } else {
    check(
      typeof s.apiKey === "string" && /^[!-~]{1,8192}$/.test(s.apiKey) && !s.apiKey.startsWith("!"),
      "请填写密钥，不支持命令。",
    )
  }
  check(integer(s.timeoutMs, 600000), "超时时间必须在 1 到 600000 毫秒之间。")
  check(
    s.headers &&
      typeof s.headers === "object" &&
      !Array.isArray(s.headers) &&
      Object.keys(s.headers).length <= 16,
    "请求头格式错误。",
  )
  for (const [name, v] of Object.entries(s.headers)) {
    check(
      /^[a-zA-Z][a-zA-Z0-9-]{0,63}$/.test(name) &&
        !/^(authorization|host|cookie|connection|content-length|transfer-encoding|x-api-key|proxy-.*|constructor)$/i.test(
          name,
        ) &&
        typeof v === "string" &&
        /^[ -~]{1,4096}$/.test(v),
      "请检查附加请求头，不能覆盖认证、主机或连接字段。",
    )
  }
  check(Array.isArray(s.models), "缺少模型列表。")
  const seen = new Set<string>()
  for (const m of s.models) {
    definition(s.api, m)
    check(!seen.has(m.id), "同一服务下模型 ID 不能重复。")
    seen.add(m.id)
  }
}
export function validate(lib: Library) {
  fields(lib, ["revision", "providers"])
  check(
    typeof lib.revision === "string" && Array.isArray(lib.providers) && lib.providers.length <= 64,
    "最多保存 64 个服务。",
  )
  const names = new Set<string>()
  let count = 0
  for (const s of lib.providers) {
    validateService(s)
    check(!names.has(s.name), "服务名称重复。")
    names.add(s.name)
    count += s.models.filter((m) => m.enabled).length
  }
  check(count <= 512, "最多同时启用 512 个模型。")
}

export function store(exe: string, dir: string, action: "read" | "write" | "bots", lib?: Library) {
  const result = spawnSync(
    exe,
    [...(dir ? ["--data-dir", dir] : []), "model-store", ...(action === "read" ? [] : ["--" + action])],
    {
      input: lib ? JSON.stringify(lib) : "",
      encoding: "utf8",
      maxBuffer: 4 * 1024 * 1024,
      windowsHide: true,
      timeout: 6000,
    },
  )
  if (result.status !== 0) {
    if (result.stderr?.includes("stale revision")) throw new Invalid("其他窗口已修改模型，请刷新页面再试。")
    if (result.stderr?.includes("model in use"))
      throw new Invalid("已有 Bot 正在使用该模型或推理档位，请先在手机上切换。")
    throw new Invalid("读写模型配置失败，请检查文件权限和大小。")
  }
  return JSON.parse(result.stdout)
}

// Keep only the current library. A save replaces the file atomically.
let cache: { stamp: string; lib: Library } | undefined
function library(): Library {
  const path = "model-library.bin"
  const st = lstatSync(path, { bigint: true })
  if (
    !st.isFile() ||
    st.size > 2162688n ||
    st.nlink !== 1n ||
    (process.platform !== "win32" && (st.mode & 0o077n) !== 0n)
  )
    throw new Fault("unauthorized")
  const stamp = [st.ino, st.mtimeNs, st.size].join(":")
  if (cache?.stamp === stamp) return cache.lib
  const lib: Library =
    process.platform === "win32"
      ? store(process.env.WTBOT_HOST_EXE!, process.cwd(), "read")
      : JSON.parse(readFileSync(path, "utf8"))
  validate(lib)
  cache = { stamp, lib }
  return lib
}
export function resolveModel(c: Config) {
  try {
    const s = library().providers.find((s) => s.id === c.provider)
    const m = s?.models.find((m) => m.id === c.modelId && m.enabled)
    if (!s || !m || c.credentialRef !== "MODEL_LIBRARY") throw new Fault("unauthorized")
    const bot = m.overrides?.find((b) => b.botId === c.botId)
    const thinking = c.thinking && c.thinking !== "default" ? c.thinking : (bot?.thinking ?? m.thinking)
    if (thinking && (!m.reasoning || !m.thinkingLevelMap[thinking])) throw new Fault("unauthorized")
    return { s, m, bot, thinking }
  } catch {
    throw new Fault("unauthorized")
  }
}

export function libraryProvider(c: Config): Provider {
  return buildProvider(resolveModel(c))
}
export function buildProvider({ s, m, bot }: ReturnType<typeof resolveModel>): Provider {
  const api = s.api
  const maxTokens = Math.min(bot?.output ?? m.output ?? m.maxTokens, m.maxTokens, 16384)
  const provider: Provider = createProvider<Api>({
    id: s.id,
    name: s.name,
    baseUrl: s.baseUrl,
    auth: {
      apiKey: {
        name: "WT-Bot",
        async resolve({ signal }) {
          return { auth: { apiKey: s.auth === "pi-openai" ? await openAIBearer(signal) : s.apiKey } }
        },
      },
    },
    models: [
      {
        id: m.id,
        name: m.name,
        provider: s.id,
        baseUrl: s.baseUrl,
        api,
        input: m.input,
        reasoning: m.reasoning,
        thinkingLevelMap: Object.fromEntries(
          levels.map((level) => [level, m.thinkingLevelMap[level] ?? null]),
        ),
        contextWindow: m.contextWindow,
        maxTokens,
        cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, ...m.cost },
        compat: m.compat,
      },
    ],
    api: adapters[api](),
  })
  return {
    ...provider,
    streamSimple(model, context, options) {
      const params = {
        ...m.samplingParams,
        ...m.samplingParamsByThinkingLevel?.[options?.reasoning ?? "off"],
        ...bot?.samplingParams,
      }
      const { temperature, ...samplingParams } = params
      // pi-ai detects ChatGPT sign-in by the canonical provider and URL.
      // Keep the distinct WT id for catalog selection and model bindings.
      const oauth = s.auth === "pi-openai"
      const request = oauth ? { ...model, provider: "openai", baseUrl: openAIBase } : model
      return provider.streamSimple(request, context, {
        ...options,
        headers: { ...s.headers, ...options?.headers },
        timeoutMs: s.timeoutMs,
        maxRetries: 0,
        cacheRetention: m.cacheRetention ?? options?.cacheRetention,
        thinkingBudgets: m.thinkingBudgets,
        maxTokens: Math.min(maxTokens, options?.maxTokens ?? maxTokens),
        temperature: oauth ? undefined : temperature,
        samplingParams: oauth ? undefined : samplingParams,
        fetch: (url, init) => {
          if (oauth && String(url) !== openAIBase + "/responses") throw new Fault("unauthorized")
          return globalThis.fetch(url, { ...init, redirect: "error" })
        },
      })
    },
  }
}
