// Pi owns its OAuth credentials and refresh lock. Never read auth.json, accept
// a command from the editor, or persist an access token in the model library.
import { execFile } from "node:child_process"
import { lstatSync, readFileSync } from "node:fs"
import { homedir } from "node:os"
import { join } from "node:path"
import { promisify } from "node:util"
import type { Definition } from "./library.js"
import { Fault } from "./protocol.js"

export const openAIBase = "https://api.openai.com/v1"
const run = promisify(execFile)
const home = () => process.env.HOME || homedir()
const agent = () => join(home(), ".pi", "agent")

async function piAuth(check: boolean) {
  const env: NodeJS.ProcessEnv = { HOME: home(), PI_CODING_AGENT_DIR: agent() }
  for (const k of [
    "PATH",
    "SystemRoot",
    "USERPROFILE",
    "LOCALAPPDATA",
    "TEMP",
    "TMP",
    "LANG",
    "XDG_CONFIG_HOME",
  ]) {
    if (process.env[k]) env[k] = process.env[k]
  }
  const args = check
    ? ["auth", "check", "--provider", "openai", "--no-refresh", "--json"]
    : ["auth", "print-bearer-token", "--provider", "openai"]
  // A refresh may rotate the token. Let Pi finish its write even on cancellation.
  const { stdout } = await run("pi", args, {
    cwd: home(),
    env,
    encoding: "utf8",
    windowsHide: true,
    timeout: 30000,
    maxBuffer: 65536,
  })
  return stdout.trim()
}

let pending: Promise<string> | undefined
export async function openAIBearer(signal: AbortSignal) {
  signal.throwIfAborted()
  // Coalesce simultaneous calls, but never keep a token after resolution.
  pending ??= piAuth(false).finally(() => {
    pending = undefined
  })
  let value: string
  try {
    value = await pending
  } catch {
    // execFile errors can include stdout and stderr.
    throw new Fault("unauthorized")
  }
  signal.throwIfAborted()
  if (!/^[A-Za-z0-9._~+/-]+=*$/.test(value) || value.startsWith("sk-")) throw new Fault("unauthorized")
  return value
}

export async function openAICatalog() {
  const state = JSON.parse(await piAuth(true))
  if (state.provider !== "openai" || state.authType !== "oauth" || state.status !== "ready")
    throw new Fault("unauthorized")
  const path = join(agent(), "models-store.json")
  const info = lstatSync(path, { throwIfNoEntry: false })
  let cached
  if (info?.isFile() && info.size <= 16 * 1024 * 1024) {
    cached = JSON.parse(readFileSync(path, "utf8")).openai?.models
  }
  const source =
    Array.isArray(cached) && cached.length
      ? cached
      : (await import("@earendil-works/pi-ai/providers/openai")).openaiProvider().getModels()
  const models: Definition[] = []
  const ids = new Set<string>()
  for (const m of source) {
    if (
      m?.provider !== "openai" ||
      m.api !== "openai-responses" ||
      (m.type && m.type !== "chat") ||
      m.baseUrl !== openAIBase ||
      typeof m.id !== "string" ||
      ids.has(m.id)
    )
      continue
    ids.add(m.id)
    const cost: Definition["cost"] = {}
    for (const k of ["input", "output", "cacheRead", "cacheWrite"] as const) {
      if (typeof m.cost?.[k] === "number") cost[k] = m.cost[k]
    }
    models.push({
      id: m.id,
      name: m.name || m.id,
      enabled: true,
      input: m.input,
      contextWindow: m.contextWindow,
      maxTokens: m.maxTokens,
      reasoning: !!m.reasoning,
      cost,
      thinkingLevelMap:
        m.thinkingLevelMap ?? (m.reasoning ? { low: "low", medium: "medium", high: "high" } : {}),
    })
    if (models.length === 512) break
  }
  return models
}
