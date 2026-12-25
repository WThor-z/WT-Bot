const $ = (s) => document.querySelector(s)
const token = location.hash.slice(1) || sessionStorage.getItem("wt-session")
history.replaceState(null, "", "/")
if (token) sessionStorage.setItem("wt-session", token)
const main = $("main"),
  notice = $("#notice")
const levels = ["off", "minimal", "low", "medium", "high", "xhigh", "max"]
const apis = {
  "openai-completions": "OpenAI Chat Completions",
  "openai-responses": "OpenAI Responses",
  "anthropic-messages": "Anthropic Messages",
}
const samples = {
  temperature: "温度 · temperature",
  top_p: "Top P",
  top_k: "Top K",
  min_p: "Min P",
  frequency_penalty: "频率惩罚",
  presence_penalty: "存在惩罚",
  repetition_penalty: "重复惩罚",
  seed: "随机种子",
}
const formats = [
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
]
const tabs = ["模型规格", "推理设置", "采样参数", "接口兼容", "价格", "Bot 覆盖", "JSON"]
let lib = { providers: [], bots: [] },
  mode = "empty",
  index = 0,
  mi = 0,
  tab = 0,
  draft,
  changed = false,
  busy = false,
  ready = false
const esc = (v) =>
  String(v ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
const btn = (name, act, style = "") =>
  '<button class="' + style + '" data-act="' + act + '">' + esc(name) + "</button>"
const note = (v) => '<div class="sub">' + esc(v) + "</div>"
const split = (a, b) => '<div class="flex split">' + a + b + "</div>"
const grid = (html) => '<div class="fields">' + html + "</div>"
const h = (t, desc = "") => "<h2>" + esc(t) + "</h2>" + note(desc)
const json = (v) => esc(JSON.stringify(v, null, 2))
const msg = (s = "", error = false) => {
  notice.textContent = s
  notice.className = error ? "error" : ""
  if (s) notice.scrollIntoView({ block: "nearest" })
}
const fail = (s) => {
  throw new Error(s)
}
async function request(route, payload = {}) {
  let res
  try {
    res = await fetch("/" + route, {
      method: "POST",
      headers: { "Content-Type": "application/json", "X-WTBot": token },
      body: JSON.stringify(payload),
    })
  } catch {
    fail("设置页连接已断开，请从桌面重新打开。")
  }
  const body = await res.json()
  if (!res.ok) fail(body?.error || "请从桌面重新打开设置。")
  return body
}
const service = () => lib.providers[index]
const value = (path) => path.split(".").reduce((v, k) => v?.[k], draft)
function field(path, title, type = "text", hint = "", locked = false) {
  const v = value(path)
  return (
    "<label>" +
    esc(title) +
    '<input data-key="' +
    path +
    '" type="' +
    type +
    '" ' +
    (locked ? "disabled" : "") +
    " " +
    (type === "number" ? 'step="any"' : "") +
    ' autocomplete="off" value="' +
    esc(v) +
    '" placeholder="' +
    esc(hint) +
    '"></label>'
  )
}
const num = (path, title, hint = "跟随服务") => field(path, title, "number", hint)
function select(path, label, choices, placeholder = "") {
  const list = Array.isArray(choices) ? choices.map((k) => [k, k]) : Object.entries(choices)
  if (placeholder) list.unshift(["", placeholder])
  return (
    "<label>" +
    esc(label) +
    '<select data-key="' +
    path +
    '">' +
    list
      .map(
        ([v, t]) =>
          '<option value="' +
          esc(v) +
          '" ' +
          (String(value(path) ?? "") === v ? "selected" : "") +
          ">" +
          esc(t) +
          "</option>",
      )
      .join("") +
    "</select></label>"
  )
}
function check(path, label) {
  return (
    '<label class="check"><input type="checkbox" data-key="' +
    path +
    '" ' +
    (value(path) ? "checked" : "") +
    ">" +
    esc(label) +
    "</label>"
  )
}
const footer = (label = "保存修改", more = "") =>
  '<div class="foot flex split">' +
  btn("取消", "cancel", "ghost") +
  '<div class="flex">' +
  more +
  btn(label, "save", "solid") +
  "</div></div>"
const bound = (s, m) => lib.bots.filter((b) => b.provider === s.id && m.id === b.modelId)
const emptyModel = (id) => ({
  id,
  name: id,
  enabled: false,
  input: ["text"],
  contextWindow: 131072,
  maxTokens: 16384,
  reasoning: false,
  thinkingLevelMap: {},
})
function tree() {
  const query = $("#search").value.toLowerCase()
  $("#tree").innerHTML =
    lib.providers
      .map((s, j) => {
        const entries = s.models
          .map((m, k) => {
            if (![m.name, m.id, s.name].join(" ").toLowerCase().includes(query)) return ""
            const used = bound(s, m)
            return (
              '<button class="entry" data-act="model:' +
              j +
              ":" +
              k +
              '" aria-pressed="' +
              (mode === "model" && j === index && mi === k) +
              '"><span>' +
              esc(m.name) +
              "<small>" +
              esc(m.id) +
              '</small></span><span class="sub">' +
              (!m.enabled
                ? "停用"
                : used.length
                  ? esc(used.length === 1 ? used[0].botId : used.length + " 个 Bot")
                  : "") +
              "</span></button>"
            )
          })
          .join("")
        if (!entries && query) return ""
        return (
          '<div class="group flex split"><span>' +
          esc(s.name) +
          "　<small>" +
          s.models.length +
          "</small></span>" +
          btn("设置", "service:" + j, "ghost") +
          "</div>" +
          entries +
          btn("＋ 添加模型", s.auth ? "openai" : "batch:" + j, "ghost")
        )
      })
      .join("") || note(query ? "没有匹配项" : "暂未添加服务")
}
function go(next, j = index, k = mi) {
  mode = next
  index = j
  mi = k
  tab = 0
  changed = false
  msg()
  if (next === "model") draft = structuredClone(service().models[mi])
  if (next === "service")
    draft =
      j < 0
        ? { name: "", api: "openai-completions", baseUrl: "", timeoutMs: 120000, models: [] }
        : structuredClone(service())
  render()
}
function home() {
  if (!lib.providers.length) go("empty", 0, 0)
  else {
    index = Math.min(Math.max(0, index), lib.providers.length - 1)
    go(
      service().models.length ? "model" : service().auth ? "service" : "batch",
      index,
      Math.max(0, Math.min(mi, service().models.length - 1)),
    )
  }
}
function editor() {
  const add = index < 0
  if (draft.auth === "pi-openai")
    return (
      h(draft.name, "使用 Pi 当前登录的 OpenAI 账号，登录和续期由 Pi 管理。") +
      grid(field("baseUrl", "OpenAI Responses", "url", "", true) + num("timeoutMs", "请求超时 · 毫秒")) +
      note("切换 Pi 账号会影响后续请求。删除这里的服务不会退出 Pi。") +
      btn("继续导入模型", "openai") +
      footer("保存设置", btn("删除服务", "remove"))
    )
  return (
    h(
      add ? "添加模型服务" : draft.name,
      add ? "同一个服务可以添加多个模型。" : "名称、地址和协议决定服务身份。更换地址请添加新服务。",
    ) +
    (add
      ? '<div class="flex space">' +
        btn("DeepSeek", "preset:0") +
        btn("OpenAI", "preset:1") +
        btn("Anthropic", "preset:2") +
        btn("自定义", "preset:3") +
        "</div>"
      : "") +
    grid(
      field("name", "服务名称", "text", "例如 个人网关", !add) +
        (add ? select("api", "接口协议", apis) : field("api", "接口协议", "text", "", true)) +
        '<div class="wide">' +
        field(
          "baseUrl",
          "Base URL",
          "url",
          draft.api === "anthropic-messages" ? "https://api.anthropic.com" : "https://api.example.org/v1",
          !add,
        ) +
        "</div>" +
        field("apiKey", "API Key", "password", add ? "仅保存在本机" : "留空沿用已保存的密钥") +
        num("timeoutMs", "请求超时 · 毫秒"),
    ) +
    "<details><summary>额外请求头" +
    (draft.hasHeaders ? "（已设置）" : "") +
    '</summary><textarea autocomplete="off" id="headers" rows="4" aria-label="额外请求头" placeholder="留空保留，输入 {} 清除"></textarea>' +
    note("JSON 键值对。密钥和已保存的请求头不会回显。") +
    "</details>" +
    '<div class="box">' +
    note("Windows 使用当前账户加密保存，Linux 使用仅本人可读写的明文文件。只添加可信服务。") +
    "</div>" +
    footer(add ? "保存并添加模型" : "保存设置", add ? "" : btn("删除服务", "remove"))
  )
}
let openAI
function openAIChoices() {
  const existing = new Set(lib.providers.find((p) => p.id === openAI.id)?.models.map((m) => m.id))
  return (
    h("导入 OpenAI", "使用 Pi 当前登录的 OpenAI 账号。只读取本机模型目录，账号权限以实际调用为准。") +
    '<div class="box">' +
    note("勾选并保存后，手机可以选择这些模型。已有模型和 Bot 设置保持不变。WT-Bot 不保存登录令牌。") +
    "</div>" +
    '<input type="search" id="filter" aria-label="筛选 OpenAI 模型" placeholder="输入模型名称或 ID">' +
    '<div class="flex space">' +
    btn("全选筛选结果", "all", "ghost") +
    btn("清空选择", "none", "ghost") +
    '<span class="sub" id="count">已选 0 项</span></div><div class="list" id="found">' +
    openAI.models
      .map(
        (m) =>
          '<label class="check"><input data-add="' +
          esc(m.id) +
          '" type="checkbox" ' +
          (existing.has(m.id) ? "disabled" : "") +
          ">" +
          esc(m.id) +
          (existing.has(m.id) ? " · 已有" : " · " + m.contextWindow.toLocaleString() + " 上下文") +
          "</label>",
      )
      .join("") +
    "</div>" +
    footer("导入并在手机启用")
  )
}
function batch() {
  return (
    h("添加模型", service().name + " · " + apis[service().api]) +
    '<div class="box">' +
    split("<span>使用已保存的凭据获取模型 ID</span>", btn("读取模型列表", "discover")) +
    note("只请求模型列表。没有列表接口时可直接粘贴 ID。") +
    "</div>" +
    '<label>模型 ID，每行一个<textarea id="ids" rows="4" placeholder="例如 org/chat"></textarea></label>' +
    '<div class="flex space">' +
    btn("全选", "all", "ghost") +
    btn("全不选", "none", "ghost") +
    '<span id="count" class="sub"></span></div><div class="list" id="found"></div>' +
    '<label class="check"><input id="enable" type="checkbox">同时在手机上启用所选模型</label>' +
    note("默认先停用。读取到的 ID 不包含完整规格，添加后请核对窗口和输出上限。") +
    footer("添加所选模型")
  )
}
function found(manual) {
  const ids = [...new Set($("#ids").value.split(/\s+/).filter(Boolean))]
  const existing = new Set(service().models.map((m) => m.id))
  $("#found").innerHTML = ids
    .slice(0, 4096)
    .map(
      (id) =>
        '<label class="check"><input data-add="' +
        esc(id) +
        '" type="checkbox" ' +
        (existing.has(id) ? "disabled" : manual ? "checked" : "") +
        ">" +
        esc(id) +
        (existing.has(id) ? " · 已有" : "") +
        "</label>",
    )
    .join("")
  count()
}
function count() {
  $("#count").textContent = "已选 " + document.querySelectorAll("[data-add]:checked").length + " 项"
}
function sampling(prefix) {
  return grid(
    Object.entries(samples)
      .filter(([k]) => service().api !== "anthropic-messages" || k === "temperature")
      .map(([k, t]) => num(prefix + "." + k, t, "继承"))
      .join(""),
  )
}
const enabledLevels = () => levels.filter((k) => draft.thinkingLevelMap[k])
function panel() {
  const m = draft,
    api = service().api
  if (tab === 0)
    return (
      grid(
        field("name", "显示名称") +
          field("id", "模型 ID", "text", "", true) +
          num("contextWindow", "上下文窗口 · tokens") +
          num("maxTokens", "模型最大输出 · tokens") +
          (service().auth
            ? ""
            : num("output", "默认回复上限 · tokens", "使用最大输出") +
              select("cacheRetention", "缓存保留", ["none", "short", "long"], "默认")),
      ) +
      '<div class="flex">' +
      check("reasoning", "支持推理") +
      '<label class="check"><input id="image" type="checkbox" ' +
      (m.input.includes("image") ? "checked" : "") +
      ">支持图片输入</label></div>" +
      note("图片仅记录模型能力，当前桌面私聊只发送文字。")
    )
  if (tab === 1)
    return (
      check("reasoning", "启用推理配置") +
      (m.reasoning
        ? grid(select("thinking", "默认强度", enabledLevels(), "适配器默认")) +
          "<h3>强度映射</h3>" +
          note("左侧为手机上的档位。填服务接受的值，留空即禁用。") +
          grid(levels.map((k) => field("thinkingLevelMap." + k, k, "text", "不支持")).join("")) +
          "<details><summary>各档思考预算 · tokens</summary>" +
          note("由支持预算的接口使用。xhigh 和 max 使用 high 的预算。") +
          grid(["minimal", "low", "medium", "high"].map((k) => num("thinkingBudgets." + k, k)).join("")) +
          "</details>"
        : note("关闭后，手机只显示默认选项。"))
    )
  if (tab === 2 && service().auth) return note("Pi 的 OpenAI 登录使用模型默认采样参数。")
  if (tab === 2)
    return (
      "<h3>默认采样</h3>" +
      sampling("samplingParams") +
      note("留空不发送，输入 0 会保留。能否使用取决于服务端。") +
      (m.reasoning
        ? enabledLevels()
            .map(
              (level) =>
                "<details><summary>" +
                level +
                " 档单独设置</summary>" +
                sampling("samplingParamsByThinkingLevel." + level) +
                "</details>",
            )
            .join("")
        : "")
    )
  if (tab === 3 && service().auth) return note("使用 OpenAI 官方 Responses 接口与 Pi 登录的默认兼容设置。")
  if (tab === 3) {
    const extra =
      api === "openai-completions"
        ? select("compat.maxTokensField", "输出上限字段", ["max_tokens", "max_completion_tokens"], "自动") +
          select("compat.thinkingFormat", "思考格式", formats, "自动") +
          select(
            "compat.thinkingTokenBudgetField",
            "思考预算字段",
            ["thinking_budget", "thinking_budget_tokens", "thinking_token_budget"],
            "自动",
          )
        : ""
    const flags =
      api === "openai-completions"
        ? [
            "supportsDeveloperRole",
            "supportsReasoningEffort",
            "supportsUsageInStreaming",
            "supportsStore",
            "supportsFinishReason",
            "supportsThinkingTokenBudget",
            "requiresReasoningContentOnAssistantMessages",
          ]
        : api === "openai-responses"
          ? ["supportsDeveloperRole", "supportsLongCacheRetention", "supportsMaxOutputTokens"]
          : ["supportsTemperature", "supportsLongCacheRetention", "forceAdaptiveThinking"]
    const labels = {
      supportsDeveloperRole: "支持 developer 角色",
      supportsReasoningEffort: "支持 reasoning_effort",
      supportsUsageInStreaming: "流式返回用量",
      supportsStore: "支持 store 字段",
      supportsFinishReason: "包含结束原因",
      supportsThinkingTokenBudget: "支持思考预算",
      requiresReasoningContentOnAssistantMessages: "历史需要 reasoning_content",
      supportsLongCacheRetention: "长缓存",
      supportsMaxOutputTokens: "支持 max_output_tokens",
      supportsTemperature: "允许温度",
      forceAdaptiveThinking: "强制自适应推理",
    }
    return (
      note(apis[api] + " · 自动时采用 pi-ai 的默认判断。") +
      grid(
        extra +
          flags.map((k) => select("compat." + k, labels[k], { true: "是", false: "否" }, "自动")).join(""),
      )
    )
  }
  if (tab === 4)
    return (
      "<h3>每百万 tokens 的美元单价</h3>" +
      grid(
        ["input", "output", "cacheRead", "cacheWrite"]
          .map((k, j) => num("cost." + k, ["输入", "输出", "读取缓存", "写入缓存"][j], "未设置"))
          .join(""),
      ) +
      note("单价传给 pi-ai 用于估算，不改变供应商账单。")
    )
  if (tab === 5) {
    const used = bound(service(), m)
    return (
      note("按 Bot ID 保存，只有该 Bot 使用此模型时生效。手机手动选择的推理档位优先。") +
      (m.overrides ?? [])
        .map(
          (o, j) =>
            '<div class="box">' +
            split("<h3>" + esc(o.botId) + "</h3>", btn("移除覆盖", "drop:" + j, "ghost")) +
            grid(
              (service().auth ? "" : num("overrides." + j + ".output", "回复上限", "继承")) +
                (m.reasoning
                  ? select("overrides." + j + ".thinking", "默认推理", enabledLevels(), "继承")
                  : ""),
            ) +
            (service().auth ? "" : sampling("overrides." + j + ".samplingParams")) +
            "</div>",
        )
        .join("") +
      '<div class="space"><label>添加 Bot ID<input id="bot" list="botList" placeholder="已建立的 Bot 或新 Bot 的 ID"><datalist id="botList">' +
      lib.bots.map((b) => '<option value="' + esc(b.botId) + '"></option>').join("") +
      "</datalist></label></div>" +
      btn("添加覆盖", "override") +
      note("当前使用者：" + (used.map((b) => b.botId).join("、") || "无"))
    )
  }
  return (
    note("与表单同步。这里只编辑模型定义，凭据留在服务设置中。") +
    '<textarea id="json" rows="21" aria-label="模型 JSON">' +
    json(m) +
    "</textarea>"
  )
}
function effective() {
  const m = draft
  const bot = m.overrides?.find((o) => o.botId === $("#preview")?.value)
  const assigned = bound(service(), m).find((b) => b.botId === $("#preview")?.value)
  const effort = m.reasoning
    ? assigned?.thinking && assigned.thinking !== "default"
      ? assigned.thinking
      : (bot?.thinking ?? m.thinking ?? "默认")
    : "off"
  const temp =
    bot?.samplingParams?.temperature ??
    m.samplingParamsByThinkingLevel?.[effort]?.temperature ??
    m.samplingParams?.temperature
  const ctx = Math.min(m.contextWindow, 131072),
    cap = Math.min(m.maxTokens, 16384, bot?.output ?? m.output ?? Infinity)
  $("#effective").textContent =
    "上下文 " +
    ctx.toLocaleString("en-US") +
    (service().auth ? "" : "　输出上限 " + cap.toLocaleString("en-US") + "　温度 " + (temp ?? "默认")) +
    "　推理 " +
    effort
  if (service().auth) {
    $("#limits").textContent = "Pi 的 OpenAI 登录不发送温度、缓存保留或回复上限。输出长度由服务决定。"
    return
  }
  $("#limits").textContent =
    (ctx < m.contextWindow || m.maxTokens > 16384 ? "Runtime 最多使用 131,072 上下文和 16,384 输出。" : "") +
    "实际输出还受本次输入长度影响。"
}
function render() {
  tree()
  if (mode === "empty")
    main.innerHTML =
      '<div class="blank">' +
      h("连接你的第一个模型", "可以添加自己的服务，也可以导入 Pi 的 models.json。") +
      '<div class="space">' +
      btn("＋ 添加服务", "new", "solid") +
      "</div>" +
      note("已有 DeepSeek 快捷设置和手动配置仍然有效。这里只管理新添加的服务。") +
      "</div>"
  if (mode === "service") main.innerHTML = editor()
  if (mode === "batch") main.innerHTML = batch()
  if (mode === "openai") main.innerHTML = openAIChoices()
  if (mode === "import")
    main.innerHTML =
      h("导入 Pi models.json", "仅添加新服务，不会覆盖已有配置。") +
      '<div class="box"><input id="file" type="file" accept=".json" aria-label="选择 models.json">' +
      note(
        "只接受明文 API Key。不会运行命令或读取环境变量。请确认这些地址可信，保存后密钥也会复制到本机模型库。",
      ) +
      '</div><div id="review"></div>' +
      footer("导入所选服务")
  if (mode !== "model") return
  const m = draft,
    p = service(),
    names = [...new Set([...bound(p, m), ...(m.overrides ?? [])].map((o) => o.botId))]
  main.innerHTML =
    split(
      note(p.name + "　/　" + apis[p.api]) + "<h2>" + esc(m.name) + "</h2>",
      tab === 6 ? note("enabled 控制手机可选状态") : check("enabled", "手机可选"),
    ) +
    '<div class="tabs">' +
    tabs
      .map(
        (label, j) =>
          '<button data-act="tab:' + j + '" aria-pressed="' + (j === tab) + '">' + label + "</button>",
      )
      .join("") +
    "</div>" +
    panel() +
    '<div class="box">' +
    split(
      "<h3>生效预览</h3>",
      names.length
        ? '<label><select aria-label="预览 Bot" id="preview"><option value="">模型默认值</option>' +
            names.map((id) => "<option>" + esc(id) + "</option>").join("") +
            "</select></label>"
        : "",
    ) +
    '<div id="effective" class="space"></div><div id="limits" class="sub"></div></div>' +
    footer("保存修改", btn("删除模型", "remove", "ghost") + btn("检查配置", "check"))
  effective()
}
function change(t) {
  const key = t.dataset.key
  if (!key) return
  const path = key.split("."),
    last = path.pop()
  let o = draft
  for (const k of path) o = o[k] ??= {}
  let v =
    t.type === "checkbox" ? t.checked : t.type === "number" && t.value !== "" ? t.valueAsNumber : t.value
  if (v === "" && key.startsWith("thinkingLevelMap.")) v = null
  if (key.startsWith("compat.") && (v === "true" || v === "false")) v = v === "true"
  if (v === "") delete o[last]
  else o[last] = v
  if (key === "reasoning") {
    if (v && enabledLevels().length === 0)
      draft.thinkingLevelMap = { off: "off", low: "low", medium: "medium", high: "high" }
    if (!v) {
      delete draft.thinking
      for (const b of draft.overrides ?? []) delete b.thinking
    }
    render()
  }
  if (key.startsWith("thinkingLevelMap.") && !v) {
    if (draft.thinking === last) delete draft.thinking
    for (const b of draft.overrides ?? []) if (b.thinking === last) delete b.thinking
  }
  if (mode === "model") effective()
}
function review(raw) {
  if (!raw.providers || typeof raw.providers !== "object" || Array.isArray(raw.providers))
    fail("文件应包含 providers 对象。")
  return Object.entries(raw.providers).map(([name, p]) => {
    const api = p.api ?? p.models?.[0]?.api ?? "openai-completions"
    const reason = !Object.hasOwn(apis, api)
      ? "未支持的协议"
      : lib.providers.some((s) => s.name === name)
        ? "服务名已存在"
        : typeof p.apiKey !== "string" ||
            !p.apiKey ||
            p.apiKey.startsWith("!") ||
            /^[A-Z_][A-Z0-9_]*$/.test(p.apiKey)
          ? "需要明文 Key"
          : !Array.isArray(p.models) ||
              p.models.some((m) => (m.api && m.api !== api) || m.baseUrl || m.headers)
            ? "请拆分不同协议、地址或请求头"
            : ""
    const service = {
      name,
      api,
      baseUrl: p.baseUrl,
      apiKey: p.apiKey,
      headers: p.headers ?? {},
      timeoutMs: 120000,
      models: reason
        ? []
        : p.models.map((m) => {
            const target = {
              ...emptyModel(m.id),
              name: m.name || m.id,
              reasoning: !!m.reasoning,
              thinkingLevelMap: {
                ...(m.reasoning ? { low: "low", medium: "medium", high: "high" } : {}),
                ...m.thinkingLevelMap,
              },
              enabled: true,
              compat: { ...p.compat, ...m.compat },
            }
            for (const k of [
              "input",
              "contextWindow",
              "maxTokens",
              "cost",
              "samplingParams",
              "samplingParamsByThinkingLevel",
              "cacheRetention",
              "thinkingBudgets",
            ])
              if (m[k] !== undefined) target[k] = m[k]
            return target
          }),
    }
    return { service, reason }
  })
}
let imports = []
document.addEventListener("input", (e) => {
  const t = e.target
  if (t.id === "search") return tree()
  if (t.id === "preview") return effective()
  if (t.id === "filter") {
    const term = t.value.trim().toLowerCase()
    for (const el of document.querySelectorAll("[data-add]")) {
      const m = openAI.models.find((model) => model.id === el.dataset.add)
      el.parentElement.hidden = !(m.id + " " + m.name).toLowerCase().includes(term)
    }
    return
  }
  if (!main.contains(t) || busy) return
  changed = true
  msg()
  if (t.id === "ids") return found(true)
  if (t.dataset.add) return count()
  if (t.id === "image") draft.input = t.checked ? ["text", "image"] : ["text"]
  change(t)
})
document.addEventListener("change", async (e) => {
  const t = e.target
  if (t.id === "file") {
    imports = []
    $("#review").replaceChildren()
    try {
      const file = t.files[0]
      if (!file) return
      if (file.size > 2097152) fail("文件超过 2 MiB。")
      const raw = await file.text()
      if (!t.isConnected || t.files[0] !== file) return
      imports = review(JSON.parse(raw))
      $("#review").innerHTML = imports
        .map(
          ({ service: p, reason }, j) =>
            '<label class="check sep"><input type="checkbox" data-import="' +
            j +
            '" ' +
            (reason ? "disabled" : "checked") +
            ">" +
            esc(p.name) +
            " · " +
            esc(p.baseUrl) +
            " · " +
            esc(reason || p.models.length + " 个模型") +
            "</label>",
        )
        .join("")
    } catch (e) {
      msg(e instanceof SyntaxError || e instanceof TypeError ? "无法读取 Pi 模型配置。" : e.message, true)
    }
  }
  if (t.dataset.key?.startsWith("thinkingLevelMap.")) {
    const el = main.querySelector('[data-key="thinking"]')
    if (el) {
      el.innerHTML =
        '<option value="">适配器默认</option>' +
        enabledLevels()
          .map((k) => "<option>" + k + "</option>")
          .join("")
      el.value = draft.thinking ?? ""
    }
  }
})
function parse(text) {
  try {
    return JSON.parse(text)
  } catch {
    fail("JSON 格式有误，请核对引号和逗号。")
  }
}
async function flushJSON() {
  if (mode !== "model" || tab !== 6) return
  const obj = parse($("#json").value)
  if (!obj || obj.id !== service().models[mi].id) fail("模型 ID 不能修改，请添加新模型。")
  const next = structuredClone(lib.providers)
  next[index].models[mi] = obj
  await request("check", { revision: lib.revision, providers: next })
  draft = obj
}
function discard() {
  return !changed || confirm("放弃尚未保存的修改？")
}
async function action(cmd) {
  const [a, j, k] = cmd.split(":")
  msg()
  if (a === "close") {
    if (!discard()) return
    await request("close")
    changed = false
    sessionStorage.removeItem("wt-session")
    $("#wt-modelstudio").textContent = "设置已关闭，可以回到 WT-Bot。"
    return
  }
  if (!ready) return
  if (["model", "service", "batch", "new", "import", "cancel"].includes(a)) {
    if (a !== "cancel" && !discard()) return
    imports = []
    if (a === "new") return go("service", -1)
    if (a === "cancel") return home()
    return go(a, j === undefined ? index : Number(j), Number(k) || 0)
  }
  if (a === "openai") {
    if (!discard()) return
    imports = []
    msg("正在检查 Pi 登录状态并读取本机目录…")
    openAI = await request("pi-openai")
    return go("openai")
  }
  if (a === "preset") {
    const [name, baseUrl, api] = [
      ["DeepSeek", "https://api.deepseek.com", "openai-completions"],
      ["OpenAI", "https://api.openai.com/v1", "openai-responses"],
      ["Anthropic", "https://api.anthropic.com", "anthropic-messages"],
      ["", "", "openai-completions"],
    ][j]
    draft = { name, baseUrl, api, timeoutMs: 120000, models: [] }
    changed = true
    render()
    return
  }
  if (a === "tab") {
    await flushJSON()
    tab = Number(j)
    render()
    return
  }
  if (a === "discover") {
    if ($("#ids").value.trim() && !confirm("替换当前候选列表？")) return
    const result = await request("list", service())
    $("#ids").value = result.ids.join("\n")
    found(false)
    msg(result.ids.length ? "请选择要添加的模型。" : "没有读到模型，可以手动填写。")
    return
  }
  if (a === "all" || a === "none") {
    for (const el of document.querySelectorAll("[data-add]:enabled")) {
      if (a === "none" || !el.parentElement.hidden) el.checked = a === "all"
    }
    changed = true
    count()
    return
  }
  if (a === "override" || a === "drop") {
    const items = (draft.overrides ??= [])
    if (a === "drop") items.splice(Number(j), 1)
    else {
      const botId = $("#bot").value.trim()
      if (!botId || items.some((o) => o.botId === botId)) fail("请输入未重复的 Bot ID。")
      items.push({ botId })
    }
    changed = true
    render()
    return
  }
  const next = structuredClone(lib.providers)
  let after = "home",
    newIndex = index,
    newMi = mi
  if (a === "remove") {
    if (!confirm("从模型库删除" + (mode === "model" ? "这个模型" : "整个服务及其模型") + "？")) return
    if (mode === "model") next[index].models.splice(mi, 1)
    else next.splice(index, 1)
  } else if (mode === "service") {
    const header = $("#headers")?.value.trim()
    if (header) draft.headers = parse(header)
    draft.baseUrl = (draft.baseUrl ?? "").trim().replace(/\/+$/, "")
    if (index < 0) {
      newIndex = next.push(draft) - 1
      after = "batch"
    } else next[index] = draft
  } else if (mode === "openai") {
    const ids = new Set([...document.querySelectorAll("[data-add]:checked")].map((t) => t.dataset.add))
    if (!ids.size) fail("请先勾选要导入的模型。")
    newIndex = next.findIndex((p) => p.id === openAI.id)
    if (newIndex < 0) newIndex = next.push({ ...openAI, models: [] }) - 1
    const models = next[newIndex].models
    newMi = models.length
    models.push(...openAI.models.filter((m) => ids.has(m.id)))
  } else if (mode === "batch") {
    const ids = [...document.querySelectorAll("[data-add]:checked")].map((t) => t.dataset.add)
    if (!ids.length) fail("请至少选择一个模型。")
    const models = next[index].models
    newMi = models.length
    for (const id of ids) models.push({ ...emptyModel(id), enabled: $("#enable").checked })
  } else if (mode === "import") {
    const selected = [...document.querySelectorAll("[data-import]:checked")]
    if (!selected.length) fail("请至少选择一项。")
    newIndex = next.length
    newMi = 0
    for (const t of selected) next.push(imports[t.dataset.import].service)
  } else if (mode === "model") {
    await flushJSON()
    next[index].models[mi] = draft
  } else return
  const data = await request(a === "check" ? "check" : "save", { revision: lib.revision, providers: next })
  if (a === "check") return msg("配置检查通过，未向模型服务发送请求。")
  lib = data
  index = newIndex
  mi = newMi
  imports = []
  $("#search").value = ""
  if (after === "batch") go("batch", index, 0)
  else home()
  msg("已保存。新请求使用最新设置，手机可通过「重新连接」刷新模型。")
}
document.addEventListener("click", async (e) => {
  const cmd = e.target.closest("button")?.dataset.act
  if (!cmd || busy) return
  busy = true
  main.inert = true
  try {
    await action(cmd)
  } catch (e) {
    msg(e.message, true)
  } finally {
    busy = false
    main.inert = false
  }
})
window.addEventListener("beforeunload", (e) => {
  if (changed) {
    e.preventDefault()
    e.returnValue = true
  }
})
try {
  lib = await request("load")
  ready = true
  home()
} catch (e) {
  main.textContent = "无法读取模型库"
  msg(e.message, true)
}
