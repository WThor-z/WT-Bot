import { libraryProvider } from "./library.js"
import { randomUUID } from "node:crypto"
import { setTimeout as delay } from "node:timers/promises"
import { lazyStream } from "@earendil-works/pi-ai/api/lazy"
import { createModels, type Provider } from "@earendil-works/pi-ai/models"
import { deepseekProvider } from "@earendil-works/pi-ai/providers/deepseek"
import { fauxAssistantMessage, fauxProvider } from "@earendil-works/pi-ai/providers/faux"
import { ensure, Fault, type Config, type Scope } from "./protocol.js"
import { piProvider } from "./pi-model.js"
import type { Pipe } from "./pipe.js"

// The server selects allowed providers. The IPC config cannot supply paths, keys or tools.
export function validateScope(config: Config) {
  ensure(config.workspaceId === "default" && !config.tools.length && !config.extensions.length, "unauthorized")
  ensure((config.provider === "deepseek" && config.credentialRef === "DEEPSEEK_API_KEY") ||
    (config.provider.startsWith("pi:") && config.credentialRef === "PI_MODEL") ||
    (config.provider.startsWith("wt:") && config.credentialRef === "MODEL_LIBRARY") ||
    (config.provider === "faux" && config.credentialRef === "test" && process.env.WTBOT_TEST_FAUX === "1"), "unauthorized")
}

function providerFor(config: Config): Provider {
  validateScope(config)
  if (config.provider.startsWith("wt:")) return libraryProvider(config)
  if (config.provider.startsWith("pi:")) return piProvider(config)
  if (config.provider === "deepseek") {
    ensure(process.env.DEEPSEEK_API_KEY?.trim(), "unauthorized")
    return deepseekProvider()
  }
  ensure(config.provider === "faux" && ["faux-1", "faux-2"].includes(config.modelId), "unauthorized")
  const fake = fauxProvider({ models: [{ id: config.modelId }], tokensPerSecond: 15, tokenSize: { min: 1, max: 1 } })
  return {
    ...fake.provider,
    streamSimple(model, context, options) {
      fake.setResponses([({ messages }) => {
        const input = messages.findLast(m => m.role === "user")?.content
        const text = typeof input === "string" ? input : input?.map(b => b.type === "text" ? b.text : "").join("")
        return fauxAssistantMessage((config.modelId === "faux-2" ? "第二模型：" : "收到：") + text)
      }])
      return fake.provider.streamSimple(model, context, options)
    },
  }
}

// One gate per storage. Pi uses streamSimple for generation and for blocking compaction.
// SDK retries are disabled so that each new durable attempt goes through this gate.
export class ModelGate {
  workId?: string
  private leases = 0

  constructor(private pipe: Pipe, private scope: Scope) {}
  get busy() { return this.leases > 0 }

  models(config: Config) {
    const provider = providerFor(config)
    // The provider's advertised window may be much larger than a desktop session's
    // memory budget. Pi derives both its compaction threshold and request limit here.
    const catalog = provider.getModels().map(model => ({
      ...model,
      contextWindow: Math.min(model.contextWindow, 131_072),
      maxTokens: Math.min(model.maxTokens, 16_384),
    }))
    const models = createModels()
    const gate = this
    models.setProvider({
      ...provider,
      getModels: () => catalog,
      getAllModels: () => catalog,
      stream() { throw new Fault("unauthorized") },
      streamSimple(model, context, options) {
        let permitId: string | undefined
        return lazyStream(model, async () => {
          permitId = await gate.acquire(options?.signal)
          options?.signal?.throwIfAborted()
          return provider.streamSimple(model, context, options)
        }, {
          onResult() {
            if (permitId) void gate.release(permitId)
          },
        }, options?.signal)
      },
    })
    ensure(models.getModel(config.provider, config.modelId))
    return models
  }

  private async acquire(signal?: AbortSignal) {
    const workId = this.workId
    ensure(workId, "blocked")
    const attemptId = randomUUID()
    for (;;) {
      signal?.throwIfAborted()
      const reply = await this.request(workId, attemptId, signal)
      if (reply.granted) return reply.permitId
      await delay(Math.max(10, Math.min(reply.retryAfterMs, 2_147_483_647)), undefined, { signal })
    }
  }

  private async request(workId: string, attemptId: string, signal?: AbortSignal) {
    // A delayed permit cannot hold up abort(). Keep its slot until the eventual response
    // and return a late grant without starting the model.
    const response = this.pipe.call("permit", this.scope, { resource: "model", attemptId, workId })
    const cancelled = Promise.withResolvers<never>()
    const abort = () => cancelled.reject(signal?.reason)
    signal?.addEventListener("abort", abort, { once: true })
    this.leases++
    try {
      const reply = await Promise.race([response, cancelled.promise])
      if (!reply.granted) this.leases--
      return reply
    } catch (error) {
      void response.then(reply => {
        if (reply.granted) void this.release(reply.permitId)
        else this.leases--
      }, () => { this.leases-- })
      throw error
    } finally {
      signal?.removeEventListener("abort", abort)
    }
  }

  private async release(permitId: string) {
    try {
      await this.pipe.call("release", this.scope, { permitId })
      this.leases--
    } catch {
      // A missing release ACK is an ownership failure. The supervisor will reclaim this epoch.
      this.pipe.fatal()
    }
  }
}
