# Pi Durable 接口与使用指南

[开发文档](README.md) · [Runtime 架构](runtime.md) · [执行引擎](pi-durable-engine.md) · 适用版本 `@earendil-works/pi-durable@1.10.0`

Pi Durable 是一个可以嵌入应用的 TypeScript 库。给它一个存储后端、一组模型和一组扩展，它负责接收输入，组织模型上下文，跑模型与工具循环，保存执行进度，并让调用方查询、订阅和恢复工作。模型接入由 pi-ai 提供。手机如何连接、谁能发消息、聊天记录展示哪些内容，由使用这个库的应用决定。

上游标记为实验性 API。这里按 [v1.10.0 文档](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/README.md)、[公开导出](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/index.ts)、[Harness 类型](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/types.ts)及 [Session、Tx 和存储类型](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/types.ts)整理。本文覆盖应用开发者常用接口，完整重载和类型约束以对应版本的声明为准。

在 WT-Bot 中，以下接口由 TypeScript 执行进程调用。Rust 负责业务接收、权限、进程调度与恢复。接入时同时参照 [Rust 与 Pi 的交接规则](runtime.md#一条消息如何完成)和[资源回收规则](runtime-resources.md)。

[会话](#创建配置和恢复会话) · [排队与停止](#发送排队和停止) · [订阅与历史](#订阅回复读取历史和管理上下文) · [工具](#工具扩展和模型调用) · [审批与唤醒](#等审批定时唤醒和子任务) · [事务](#自定义状态与原子提交)

## 从一条消息看懂对象

想跟着源码走一遍，可以看[执行引擎与实际提交记录](pi-durable-engine.md)。里面用 SQLite 分别跑了直接回答和调用一次读页工具的情况。

假设用户问“第八页讲了什么”，模型需要先调用一次读页工具。

```text
Conversation.submit(input) → Submission
  ├─ 记录用户输入                         pi.user
  ├─ 第一次模型调用，决定读第八页           pi.generation → pi.assistant（工具调用）
  ├─ 工具执行，可能等待用户确认             pi.tool → pi.tool-result
  ├─ 第二次模型调用，用读到的原文回答       pi.generation → pi.assistant（正文）
  └─ Submission 结算为 done，answer 指向最终 Entry
```

这里省略了提示词等系统记录。上面有一次提交、一次 run、两轮 turn、多条 Entry 和多个 Task。工具调用本身也能生成一条 assistant 记录。要找这次提问的答案，用提交结果中的 `answer`，直接取最后一条消息容易串到别的提交。

| 对象 | 含义 | 需要保留的标识 |
| --- | --- | --- |
| Storage / Session | Storage 负责落盘。Session 提供事务、文档和观察接口 | 存储位置。同一份存储只安排一个写入进程 |
| Harness | 在 Session 上增加模型、工具和任务调度，能管理多个 Conversation | 重新打开时重新提供模型和扩展代码 |
| Conversation | 有自己的历史、配置、待处理输入和运行状态 | `conversationId`，与产品的 Bot ID 分开 |
| Agent | 当前会话使用的模型、指令、工作目录和工具配置 | `pi.agent` 保存选择，运行时从注册表解析 |
| Submission | 一次输入、写记录或继续执行的凭据 | 调用方分配 `requestId`，Pi 返回 `submission.id` |
| Entry | 已写入历史的不可变记录 | `entry.id`，用来定位原文、答案或分支点 |
| Document | 可以在事务里更新的结构化状态 | 文档类型、作用域、可选的 key |
| Task | 可以停下来、保存检查点、恢复的工作 | `taskId`，用于查询、等待、发信号或中止 |

注意两个不同的 context。每次异步调用末尾的 `ctx` 是 Chord 的取消与追踪上下文。`await c.context(ctx)` 才是查看模型上下文的接口。

## 提交与恢复示例

下面用官方的 faux 模型预设答案，便于看清流式更新、保存和重复提交。脚本只访问本地 SQLite，无需 API Key。使用独立空目录，Node.js 至少 22.19.0，本文用 26.5.0。

```sh
npm init -y
npm install --save-exact @earendil-works/pi-durable@1.10.0 @earendil-works/pi-ai@1.10.0 @earendil-works/chord@1.10.0
```

将下面代码保存为 `resume.mjs`，在同一目录连续两次运行 `node resume.mjs`。

```js
import { BACKGROUND_CONTEXT as ctx } from "@earendil-works/chord/context"
import { createModels } from "@earendil-works/pi-ai/models"
import { fauxAssistantMessage, fauxProvider } from "@earendil-works/pi-ai/providers/faux"
import { AssistantEntry, Harness, createRegistry } from "@earendil-works/pi-durable"
import { openNodeSqliteStorage } from "@earendil-works/pi-durable/storage/sqlite/node"

const models = createModels()
const fake = fauxProvider({ tokensPerSecond: 20, tokenSize: { min: 1, max: 1 } })
fake.setResponses([fauxAssistantMessage("我们上次读到了第八页。")])
models.setProvider(fake.provider)
const storage = await openNodeSqliteStorage("./resume.sqlite")
const h = await Harness.open(storage, { models, registry: createRegistry() }, ctx)
try {
  const c = await h.root(ctx, { agent: { model: { provider: "faux", modelId: "faux-1" } } })
  const w = await c.watch(ctx)
  try {
    const text = msg => msg?.content?.filter(b => b.type === "text").map(b => b.text).join("")
    function show(view) {
      const part = text(view.docs["pi.live"]?.generation?.message)
      if (part) console.log("进行中", part)
    }
    show(w.value)
    w.start(call => { if (call.kind === "value") show(call.value) })
    h.resume()
    const s = await c.submit({ type: "input", content: "上次读到哪了？", requestId: "read-1" }, ctx)
    const end = await s.wait(ctx)
    console.log("提交", s.id, end.status, "本进程模型调用次数", fake.state.callCount)
    if (end.status === "done" && end.type === "input") {
      const entry = await c.commit(tx => tx.entry(AssistantEntry, end.answer), ctx)
      console.log("答案", end.answer, text(entry?.model?.[0]))
    } else if (end.status === "unanswered") {
      console.log("未得到答案", end.reason)
    }
  } finally {
    await w.stop()
  }
} finally {
  await h.close(ctx)
}
```

第一次看到进行中的文本和最终答案，模型调用一次。第二次进程重新打开同一数据库，沿用 `read-1`，取回同一个提交和答案，模型调用零次。中间更新次数取决于生成速度。若要模拟用户主动再问一次，给下一条输入分配新编号。预设回答只用于验证执行流程，无法证明模型记住了哪一页。

真实模型使用独立数据库，避免发送示例历史。替换模型时，把 `fake` 相关代码及计数输出移除。以 [pi-ai 的 DeepSeek provider](https://github.com/earendil-works/pi/blob/v1.10.0/packages/ai/src/providers/deepseek.ts) 为例，导入 `deepseekProvider`（路径 `@earendil-works/pi-ai/providers/deepseek`），调用 `models.setProvider(deepseekProvider())`，由运行进程读取 `DEEPSEEK_API_KEY`。对已有会话调用 `await c.configure({ model: { provider: "deepseek", modelId: "deepseek-flash" } }, ctx)`，然后使用新请求号。这里的 ID 来自该版模型目录，未请求线上服务。

## 创建、配置和恢复会话

下文沿用示例中的 `h`、`c`、`s` 和 `ctx`。代码片段说明调用位置，业务变量由调用方提供。

| 目的 | 调用方式 | 行为 |
| --- | --- | --- |
| 打开 | `Harness.open(storage, { models, registry, settings }, ctx)` | 返回可驱动任务的 Harness。只需底层事务时可用 `createSession(storage)` |
| 取得根会话 | `await h.root(ctx, { agent })` | 首次创建才应用初始化参数。一个存储有一个根会话 |
| 新建独立会话 | `await h.createConversation({ ownership: { kind: "ownerless" }, agent }, ctx)` | 保留返回的 ID，下次用 `await h.conversation(id, ctx)` 取回，找不到返回 undefined |
| 列出现有会话 | `await h.commit(tx => tx.scanConversations({}, 50), ctx)` | 按页读取记录，后续把游标传给 scanConversations |
| 调整配置 | `await c.configure({ instructions: "按原文页码回答", maxTurns: 6 }, ctx)` | 用 `await c.agent(ctx)` 读实际生效值。可选模型、thinkingLevel、cwd、extensions、tools、modelTools。传 null 可让对应字段回到宿主默认值 |
| 分支 | `await c.fork(entryId, { ownership: { kind: "ownerless" } }, ctx)` | 从指定历史位置独立继续，得到新的会话和 provider 会话标识 |
| 恢复调度 | `h.resume()` | 打开后调用。提交、等待等操作也能启动调度。只读模式不能执行 |
| 关闭 | `await h.close(ctx)` | 关闭执行环境与存储，未完成工作可在重开后恢复。观察 `h.closed` 可以区分正常关闭与存储故障 |

`settings` 适合统一设置模型请求重试、进度更新、自动压缩、工具并行和排队策略。配置与扩展实现要由进程重新提供。临时测试用 `new MemoryStorage()`，长期运行可用 SQLite。可选后端还有 JSONL、IndexedDB、Chord Store 与 Cloudflare Durable Object。Node SQLite 默认 WAL + NORMAL，进程崩溃恢复与整机断电持久性需要分开评估。[存储说明](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/README.md#storage)

长时间运行时，结合 [上下文与文档的保留期限](runtime-resources.md#pi-的内存保留)设置 `settings.contextRetentionMs` 和 `settings.documentRetentionMs`。最后一个观察者离开时调用 `w.stop()`，使用底层观察接口的代码要释放自己的订阅。

## 发送、排队和停止

| 提交给 `await c.submit(draft, ctx)` 的 draft | 适用场景 |
| --- | --- |
| `{ type: "input", content: "继续讲", requestId }` | 正常提问。content 也能传 pi-ai 支持的用户内容块。忙时默认 followUp |
| `{ type: "input", content: "只看第二版", whenBusy: "steer" }` | 在可接纳补充的边界交给当前工作。已经开始的工具不会因此自动取消。若本轮先给出最终答案，补充可能进入下一轮 |
| `{ type: "input", content: "立即处理", whenBusy: "reject" }` | 忙时抛 ConversationBusy。需要空闲时拒绝，可设 `whenIdle: "reject"`，抛 ConversationIdle |
| `{ type: "write", entry: { kind: "wt.note", data: "打开第八页" } }` | 只记一条应用事件，不触发生成。只有 kind 和 data 时模型看不到它。影响模型的写入会等合适的边界 |
| `{ type: "continue" }` | 不加新用户消息，让模型接着处理尚未回答的上下文。忙时拒绝，已答完可能返回 nothing_to_answer |

**接收与回答是两次不同的确认。** `submit` 返回即表示已接纳。`await s.status(ctx)` 查当前记录，`await s.wait(ctx)` 等终态。输入可能先是 queued（还在队列），再是 placed（已进入历史和运行），最后是 done 或 unanswered。空闲时可以直接 placed，撤回时也可以从 queued 直接结束。写入完成只有 entry，正常问答完成才有 answer。多条输入可能共享一个 answer。

**重试必须知道原会话。** 只有请求号时，用 `await h.commit(tx => tx.submissionByRequest(c.id, requestId), ctx)` 查记录。只有提交号时，用 `await h.submission(id, ctx)` 找回可等待的对象。去重范围是同一存储中的同一会话。相同 requestId 即使换了正文也可能返回旧提交。应用若要求冲突报错，需另存并检查接收对象和内容摘要。去重也不负责恢复发送顺序。

| 用户意图 | 调用 | 容易遗漏的情况 |
| --- | --- | --- |
| 离开页面 | `await w.stop()` 或取消等待使用的 ctx | 观察结束，执行继续 |
| 撤回排队中的一条 | `await s.abort(ctx)` 或 `await h.abortSubmission(id, ctx, c.id)` | 返回 aborted、already_placed 或 settled。按 ID 操作也可能 not_found。已 placed 就不能用此方法撤回 |
| 停止当前会话工作 | `await c.abort(ctx)` | 默认还撤掉排队输入，排队写入保留，通常不跨后台任务边界。显式传第二参数 `{ background: true }` 会扩大范围 |
| 让排队追问保留 | 提交追问时设 `onAbort: "keep"` | 停止后仍 queued，要由下一次输入或 continue 推进。主动单条撤回仍生效 |
| 中止指定任务 | `await h.abortTask(taskId, ctx)` | marked 表示已标记。用 `await h.waitForTask(taskId, ctx)` 核对最终结果 |

`settings.followUpMode` 和 `steeringMode` 默认均为 `"one-at-a-time"`，也能设为 `"all"`。运行失败后 `afterFailedRun` 默认 `"keep"`，也可以选择 `"continue"` 或 `"withdraw"`。失败后的队列策略和主动停止的策略分开设置。[上游队列示例](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/test/examples/19-inbox.ts)

## 订阅回复、读取历史和管理上下文

`c.watch(ctx)` 给出当前视图和后续变化。先处理 `w.value`，再 `w.start(listener)`。回调中的 `call.value` 是新视图，`call.ops` 是变化操作。慢消费者收到的中间状态可能被合并。流式文本是当前快照，渲染时替换同一条消息的内容，把每次快照追加到末尾会出现重复文字。

| 读取位置 | 用途 |
| --- | --- |
| `view.docs["pi.live"]` | `run` 看当前工作，`generation.message.content` 取流式内容块，`generation.retry` 看重试，`tools` 看工具进展，`runFailure` 看最近失败 |
| `view.docs["pi.inbox"]` | 已接收、待放入历史的条目。与手机本地还没送达的队列分开 |
| `view.docs["pi.agent"]` 和 `view.docs["pi.provider"]` | 会话级配置、provider 侧会话标识 |
| `view.docs["pi.usage"]` 和 `await h.usage(ctx)` | 分别查看单个会话与全 Session 的 token、费用和工具用量 |
| `view.entries` | 最近历史窗口，默认从最新 50 条开始，超过 100 条时缩回 50 条。包含系统、工具等非聊天记录 |
| `await c.entries({}, 50, undefined, ctx)` | 分页查历史，默认从新到旧。查询可设 `order: "ascending"`，下一页传返回的游标 |
| `(await c.context(ctx)).messages` | 查看当前组装的模型消息。传第二参数 `{ at: entryId }` 可查看某个历史位置的上下文 |

节点重连时默认取得当前视图。需要补掉线期间的历史时，可用 `new ConversationTranscript((q, n, x) => c.entries(q, n, undefined, x))` 管理已读窗口。每次 `merge(view)`，用 `loadEarlier(ctx)` 加载更早内容、`fillGap(gap, ctx)` 补中间缺口，重新订阅时传 `c.watch(ctx, transcript.resume)`。详见[示例 31](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/test/examples/31-transcript.ts)。

**流式显示与落盘存在时间差。** 默认部分正文与工具输出按约 100 ms 的间隔限频，`settings.progress.persistWithinMs` 默认 1000 ms。进程崩溃可能丢失末尾部分。调度恢复时，在途模型请求按失败尝试处理，可能重新请求模型。恢复工作不保证从上次画面最后一个字接写。[恢复说明](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/README.md#failures-and-recovery)

下面三种操作都会改变模型后续看到的内容。

- `const id = await c.compact("保留页码和未解决问题", ctx)` 发起摘要任务。用 `h.waitForTask(id, ctx)` 取得任务结果。若返回了 submissionId，还需核对这条摘要写入是否生效。支持自动压缩，原历史仍在。
- `await c.reset("接下来只讨论实验方法", ctx)` 开启新的模型上下文，保留旧记录，可带交接文本。若要立即触发生成，空闲时再提交 continue。删除数据需要独立方案。
- `await c.fork(entryId, options, ctx)` 保留原会话，从指定记录另开分支。适合尝试另一条推理路线。

## 工具、扩展和模型调用

`createRegistry()` 初始有生成、工具、压缩三种内置任务。要让模型具备具体能力，把实现打包为具名扩展。以下为最小只读工具示意，额外依赖 `@earendil-works/pi-schema@1.10.0`。在打开 Harness 前创建并传入这个 registry。

```js
import { obj, str } from "@earendil-works/pi-schema"
import { defineTool, defineExtension, section } from "@earendil-works/pi-durable"

const preview = defineTool({
  name: "preview",
  description: "按页码读取示例教材",
  parameters: obj({ page: str() }),
  replay: "safe",
  execute: async ({ page }) => ({
    output: [{ type: "text", text: page === "8" ? "第八页介绍注意力机制。" : "无此页" }],
    details: { page }
  })
})
const registry = createRegistry()
registry.install(defineExtension({
  name: "reader",
  sections: [section("reading", () => "回答时注明页码。")],
  tools: [preview]
}))
```

注册完成后还需要模型实际发起工具调用。离线测试可从 faux provider 模块额外导入 `fauxToolCall`，把前文示例中的预设回答替换成下面两轮。使用新的空数据库，将工具定义放在打开 Harness 前，把打开参数里的 `registry: createRegistry()` 改成 `registry`。

```js
fake.setResponses([
  fauxAssistantMessage(fauxToolCall("preview", { page: "8" }), { stopReason: "toolUse" }),
  fauxAssistantMessage("第八页介绍注意力机制。")
])
```

| 入口 | 用法 |
| --- | --- |
| `defineTool` | 参数用 schema 描述。execute 接收参数、api 和 ctx。output 给模型，details 给界面，声明 structuredOutputSchema 后可用 structuredOutput 给程序 |
| `api.executeTool` | 从工具内部调用其他工具。嵌套调用独立记录，可用 key 关联重放结果 |
| `defineExtension`、`section`、`wrapTool`、`wrapSection` | 将工具、提示词片段、包装逻辑、钩子和任务打包。registry.install 同名替换，registry.uninstall 移除 |
| `hook(GenerationTask, {...})` | beforeRequest 调整一次请求的消息，beforeProviderRequest 调整 provider 请求体，afterResponse 观察返回。onYield 可要求再处理，afterTools 和 afterRun 可安排后续任务 |
| `hook(ToolTask, {...})` | beforeTool 可以阻止、调整参数或等待决定。afterTool 可处理结果。挂起再唤醒可能重新经过钩子 |
| `/tools` 和 `/env/node` | 注册 CodingTools 后可用 read、write、edit、bash。必须提供执行环境，如 `env: ({ cwd }) => new NodeExecutionEnv({ cwd: cwd ?? process.cwd() })`。按需选择能力，cwd 本身不定义访问权限 |
| `/tool-search`、`/codemode`、`/images/fit` | 分别用于按需发现工具、在沙箱脚本里组合工具、按模型输入限制处理图片。见[公开子路径](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/package.json) |

`tools` 限制会话启用的工具，`modelTools` 控制直接展示给模型的工具。仅隐藏模型入口时，其他工具仍可能发起嵌套调用。扩展重启后需要重新安装。工具执行中断默认按 `replay: "unsafe"` 处理，标为 safe 才允许恢复时重跑。涉及外部写入时，须另外设计操作编号和结果核对，仅凭 requestId 无法确保外部操作只发生一次。

## 等审批、定时唤醒和子任务

下面把确认逻辑加到上面的 preview 工具。使用 `defineSignal` 定义允许传入的值，在工具真正执行前通过钩子等待。这里用固定示例文件与页码，实际产品还要校验设备、操作对象、版本、有效期以及权限。

```js
import { bool } from "@earendil-works/pi-schema"
import { defineSignal, hook, ToolTask } from "@earendil-works/pi-durable"

const Decision = defineSignal({ name: "wt.decision", version: 1, schema: obj({ allow: bool() }) })
registry.install(defineExtension({
  name: "gate",
  hooks: [hook(ToolTask, {
    beforeTool: async (call, api, ctx) => {
      if (call.name !== "preview") return
      const key = "page-" + call.arguments.page
      const state = await api.readSignal(Decision, key, ctx)
      if (!state) {
        const until = await api.memo("deadline-" + key, api.now() + 60000, ctx)
        return { sleep: { signals: [Decision.key(key)], until } }
      }
      if (state.kind !== "value" || !state.value.allow) return { block: "未获允许" }
    }
  })]
}))
```

Rust 服务从待处理记录取得工具的 `api.taskId` 和 key。校验授权后，由 TypeScript 进程在独立的控制路径上执行 `await h.signal(taskId, Decision, "page-8", { allow: true }, ctx)`。不要先等待 `s.wait(ctx)` 返回才处理批准。信号结果有 delivered、duplicate、invalid、closed、not_found。delivered 表示决定已送达，执行结果要另外查询。Rust 服务保存可读的操作说明及任务映射。[上游审批示例](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/test/examples/44-approval-gate.ts)

| 想做的事 | 接口与流程 |
| --- | --- |
| 自定义长期任务 | `defineTask({ name, version, initial, phases, abort })`，通过扩展的 tasks 注册。`c.commit(tx => tx.createTask(MyTask, input, { ownership: { kind: "conversation" } }), ctx)` 返回 taskId，然后 `h.resume()` |
| 保存执行位置 | 在 phase 内用 `runtime.commit` 提交 checkpoint 和状态。pending 可运行，running 正在执行，waiting 等子任务，sleeping 等时间或信号，completing 等所属工作收尾，terminal 已结束 |
| 等时间或外部输入 | 任务提交 sleeping、until 或 signals 和下一阶段的 checkpoint。工具的 execute 可返回 `{ kind: "sleep", ... }`。唤醒后读取已保存值。[示例 39](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/test/examples/39-ask-a-person.ts) |
| 进程按需退出 | `h.wake()` 返回 active 和可选的 at，`onWake` 通知变化。配置 `onWake` 后由 Rust 安排定时唤醒，到期时通知原执行进程或重开存储后调用 `resume()`。详见[唤醒与安全退出](runtime-resources.md#唤醒与安全退出) |
| 子 Agent | 在工具的 `api.commit` 内创建归属于该任务的子会话，用 `api.conversation(id)` 提交工作。子会话的结果可用 notify 和 SubmissionSettled 唤醒父任务。前台与独立后台的中止范围不同。[前台示例](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/test/examples/21-subagent-foreground.ts) |
| 定位卡住的位置 | `await h.inspect(ctx)` 看活跃任务和未结算提交，`h.getTask(id, ctx)` 查单项，`h.watchTaskGraph(ctx)` 订阅任务关系。`c.waitForIdle(ctx)` 和 `h.waitForIdle(ctx)` 默认不等待独立后台工作 |

想单独复现批准路径，可以把上面的 gate 扩展装到 reader 所在的 registry，在全新数据库中运行。将下面的测试代码放在前文示例的 `submit` 之后、`wait` 之前。它假设只有一个读页任务，设置了 5 秒查找上限。实际接入时必须用准确的待批操作映射查找任务。

```js
const deadline = Date.now() + 5000
let task
while (!task && Date.now() < deadline) {
  const page = await c.commit(tx => tx.scanTasks({}, 100), ctx)
  task = page.items.find(t => t.kind === "pi.tool" && t.state.status === "sleeping")
  if (!task) await new Promise(resolve => setTimeout(resolve, 10))
}
if (!task) throw Error("未发现等待中的示例工具")
console.log(await h.signal(task.id, Decision, "page-8", { allow: true }, ctx))
```

## 自定义状态与原子提交

`defineDoc` 定义单份结构化文档，`defineDocFamily` 定义按 key 区分的一组文档。下面按请求号分别取一条接收记录，用 `admit` 将它和输入放在同一笔 Pi 事务里。重试时只读取这一条记录，无需加载全部请求历史。

示例只比较短文本。正式接入由 Rust 核对原始请求和接收对象，向执行进程传递稳定的工作编号。若还需要 Pi 内部的接收记录，应限制单条记录大小，使用版本、摘要或引用，并定义保留期限。

```js
import { defineDocFamily } from "@earendil-works/pi-durable"

const Receipt = defineDocFamily({
  kind: "wt.receipt", version: 1, family: true, scope: "conversation",
  history: "latest", fork: "initial",
  initial: () => ({ id: null, content: null }), checkpointWhen: () => false
})
async function receive(c, requestId, content) {
  return c.commit(async tx => {
    const old = await tx.submissionByRequest(c.id, requestId)
    const saved = await tx.doc(Receipt, c.id, requestId, null)
    if (old) {
      if (saved.id !== old.id || saved.content !== content) throw Error("请求编号冲突")
      return old.id
    }
    if (saved.id !== null) throw Error("接收记录与提交不一致")
    const id = await c.admit(tx, { type: "input", requestId, content })
    saved.id = id
    saved.content = content
    return id
  }, ctx)
}
```

- `submit` 自己完成事务并返回 Submission。`admit` 参与调用者的事务，返回提交 ID，外层成功提交后才生效。每笔事务先做表读取，再 admit，不能在其他表写入之后调用。文档可以在前后读写。
- 回调内只通过 tx 读取，不要在其中等待外部的 Harness 查询。回调抛错会整体回滚。事务只覆盖这一份 Session，无法连同手机数据库或另一个服务的数据库一起提交。
- 用 `h.snapshot(Receipt, c.id, requestId, ctx)` 读值，`h.watchDoc(Receipt, c.id, requestId, ctx)` 订阅。需要按历史位置回看时选择 rewindable 会话文档，配合 snapshotAsOf。更底层有 observeDoc、observeConversation、observeTaskGraph 和 observeCommits，处理同步观察回调时不要阻塞。
- 保存结构化进度之后，还需由应用决定哪些内容进入提示词、何时更新、谁能查看。自动压缩、原始聊天记录和跨会话长期记忆有不同的用途。

`receive` 返回提交 ID。需要等待结果时，用 `await h.submission(id, ctx)` 取回句柄，检查是否存在后调用 `wait(ctx)`。仅做事务提交并希望工作在后台继续时，记得通过 `h.resume()` 启动调度。
