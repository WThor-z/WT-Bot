# Rust 与 TypeScript 的 IPC v1

[Runtime 架构](../runtime.md) · [消息类型](ipc-v1.ts) · [业务存储](storage.md) · [进程管理](supervisor.md)

这份协议只用于 Rust 服务与它启动的本机 Node.js 子进程。手机使用业务请求号和可见消息 ID，不接触 Pi 存储、任务 ID 或本机文件路径。字段和消息方向以 [ipc-v1.ts](ipc-v1.ts) 为准，以下约定说明何时收发、如何限流以及怎样处理失败。

已实现的调用见 [Rust 管道](../../runtime/src/worker.rs)和 [TypeScript 分派](../../runtime/worker/src/index.ts)。当前支持 `chat` 角色、纯文本、模型配额、唤醒和两阶段关闭。`job`、`approval`、`signal`、工具、引用及对象正文是预留协议。超出内联容量的回复会报告 `output_too_large`，原始答案保留在 Pi 中。测试会核对本页引用的消息类型与[执行进程中的定义](../../runtime/worker/src/ipc-v1.ts)是否一致。

## 配置和可见回复

每次提交携带接收时固定的 [Bot 配置](bots.md)。`Config` 可含 `displayName`、`avatar` 和 `thinking`，省略时分别采用 Bot ID、空头像和 Pi 的默认行为。执行进程只将模型、提示词、思考强度等执行参数交给 Pi。切回默认时显式清除之前配置的思考强度。Rust 和 TypeScript 要一起升级，旧版严格校验器可能拒绝新增字段。

模型库的 `credentialRef` 固定为 `MODEL_LIBRARY`。服务标识、模型 ID 和手机选择的档位随 Bot 配置版本固定。Worker 在执行新请求时从本机模型库取密钥和参数，队列中的工作也可能读到后保存的采样设置。IPC 不传服务密钥、请求头或文件路径。可选档位为 `default`、`off`、`minimal`、`low`、`medium`、`high`、`xhigh` 和 `max`，实际集合由模型目录决定。

内联回复除 `kind` 和 `text` 外可含 `usage`，固定为 `input`、`output`、`cacheRead`、`cacheWrite`、`totalTokens` 五个非负安全整数。计数来自最终的 Pi 助手消息。未报告有效总量、离线 faux 或旧记录时省略这一项。供应商原始对象、费用字段和推理内容不写入业务回复。历史数据无需重新计算。

## 帧与版本

- Rust 写入子进程的 stdin，从 stdout 读取。两个方向分别由单个写入器串行发送完整帧。stdout 专用于协议，诊断日志写 stderr。当前宿主直接丢弃子进程 stderr，避免保留模型请求、正文或凭据。
- 每帧由 4 字节无符号大端长度和一个 UTF-8 JSON 对象组成。长度按正文的实际字节数计算，不含前缀。首版上限取 1 MiB。按长度读满，支持一次读到半帧或多帧。零长度、超长、非法编码、损坏 JSON 或帧中途 EOF 时终止该通道，转入恢复流程，避免在未知边界继续解析。
- 首帧必须是 Rust 发出的 `hello`。子进程回显本次启动的 `workerId` 和实际 Pi 版本。协议版本不匹配、进程角色错误或 Pi 版本未经兼容性确认时，禁止打开写存储。当前接口基于 Pi Durable 1.10.0。
- 双方在反序列化时校验方向、消息种类、方法、作用域和字段。Rust 可按 `kind`、`method` 或 `event` 分派到对应的枚举。TypeScript 在校验后才使用联合类型。所有数字均为 JavaScript 安全整数。时间戳为 Unix 毫秒，持续时间为毫秒，编号和代次为正整数。业务 ID 是非空字符串。

## 三种编号

| 字段 | 有效范围 | 重试与顺序 |
| --- | --- | --- |
| `id` | 一次 IPC 调用。调用方分配，Rust 与 TypeScript 分别使用 `h-` 和 `w-` 前缀 | 响应原样回显 `id`、`method`、`scope`。每次新调用分配新 ID |
| `scope` | 进程级调用为 `null`，其余为 `{sessionId, epoch}` | 每次打开存储前由 Rust 持久递增代次。双方拒绝已关闭或代次过期的消息。旧通道响应不能使新进程取得写入权 |
| `workId` | 跨重试、重连和重启保持稳定 | 从业务库查原工作，也用作 Pi 的请求号。禁止用 IPC 调用 ID 做提交去重 |

`call` 有且只有一个 `result` 或 `error` 响应，断线时可能收不到。`event` 无响应。每个打开的 Session 用一个递增 `seq` 给实际写出的事件编号，允许跳号。接收端分别按事件类型及目标工作判断新旧。只有同一代次的最新进度能更新当前回复。结算后拒收该工作的进度。

## 一次私聊如何经过管道

下方每行是省略长度前缀的一帧。此时双方已完成握手并打开同一 Session。Rust 先认领工作，收到提交号就能释放这次调用。TypeScript 独立等待最终结果，期间双方仍可收发控制消息。

```jsonl
{"v":1,"kind":"call","id":"h-3","method":"submit","scope":{"sessionId":"s7","epoch":4},"body":{"workId":"w9","config":{"botId":"b2","version":3,"provider":"example","modelId":"reader","credentialRef":"key1","instructions":"回答时给出页码。","workspaceId":"space2","tools":[],"extensions":[]},"input":{"text":"上次读到哪了？"}}}
{"v":1,"kind":"result","id":"h-3","method":"submit","scope":{"sessionId":"s7","epoch":4},"body":{"status":"placed","submissionId":8}}
{"v":1,"kind":"call","id":"h-4","method":"watch","scope":{"sessionId":"s7","epoch":4},"body":{"workId":"w9","enabled":true}}
{"v":1,"kind":"result","id":"h-4","method":"watch","scope":{"sessionId":"s7","epoch":4},"body":{"ok":true}}
{"v":1,"kind":"event","event":"progress","seq":1,"scope":{"sessionId":"s7","epoch":4},"body":{"workId":"w9","text":"第八"}}
{"v":1,"kind":"call","id":"w-1","method":"settled","scope":{"sessionId":"s7","epoch":4},"body":{"workId":"w9","status":"done","submissionId":8,"answerId":10,"output":{"kind":"inline","text":"第八页。"},"stopReason":"stop"}}
{"v":1,"kind":"result","id":"w-1","method":"settled","scope":{"sessionId":"s7","epoch":4},"body":{"ok":true}}
```

上面只列与问答有关的帧，省略配额和唤醒通知。短回答可能没有进度帧，查回原提交时 `submit` 也可能直接返回终态。所有终态都交给 Rust 的同一条结算路径，按工作、原提交和答案编号幂等合并。

## 宿主发起的调用

| 方法 | 执行进程的动作 | 成功响应的含义 |
| --- | --- | --- |
| `open` | 核对工作区、允许的能力与根会话绑定。新建存储前检查模型凭据，已有绑定可以不带密钥核对已生成的答案。先不启动调度 | 返回实际 Conversation ID 和唤醒状态。Rust 保存绑定之后才能派发 |
| `inspect` | 按 `workId` 查原提交、读取 `wake()` 和 `pi.live.run` | 返回 `absent`、在途或已结算的提交。读库错误不能转成 `absent` |
| `submit` | 先查原提交。仅在不存在且会话可接收时配置模型，调用 `c.submit({type:"input", requestId:workId, whenBusy:"reject", ...}, ctx)` | Pi 已接收。返回提交 ID 与状态，不能等待模型完成才回应 |
| `watch` | 对当前工作启用或关闭观察。启用时先处理 `w.value`，再消费更新 | 同一工作重复启用只留一个观察者。取消观察保留结算逻辑 |
| `stop` | 串行核对目标归属，按下文规则停止 | `stopping` 表示正在停止，结果等 `settled` 或 `inspect` 核对 |
| `resume` | 调用 `h.resume()`，对已核对的在途提交恢复结算监听 | 返回当前唤醒状态。相同提交只保留一个等待者 |
| `signal` | 校验工作、操作和任务映射，按原信号键调用 `h.signal` | 原样返回投递结果，操作结果另查 |
| `prepareClose`、`close` | 停止接收新工作，核对无活动后交接最近期限，用一次性令牌关闭该存储 | 见[关闭顺序](supervisor.md#关闭与唤醒)。单个存储关闭后，进程可继续服务其他会话 |
| `isolate` | Rust 已持久记录会话阻塞原因，按原 `scope` 关闭这份 Harness，保留待核对工作 | 关闭成功才移除该会话，其他会话继续执行。关闭失败则回收进程，避免同一存储出现两个写入者 |
| `ping`、`shutdown` | 报告通道可用，或在全部存储关闭后确认并退出 | 宿主等待进程退出并回收句柄。心跳无法证明模型在推进 |

恢复遇到 `done` 或 `unanswered` 时直接读取原提交。仍需调用模型的在途工作在恢复前检查凭据，缺失时阻塞对应会话。恢复配置并重启服务后，用 `retry <bot>` 核对原工作。新请求仍需通过模型配置和凭据校验。

**会话繁忙与进程活跃要分别判断。** `inspect.busy` 表示根会话仍有 `pi.live.run`，包括等待工具和收尾。`wake.active` 表示当前存储有需要推进的工作。工具等审批时，可能出现 `busy = true` 和 `active = false`。此时可以交接并释放进程，仍需保留当前会话的执行归属。

**同一会话的提交与停止按顺序处理。** 停止请求到达数据库线程时，先使该工作尚未写出首字节的派发失效，再写入停止意图。取消与首次非阻塞写互斥。取消成功后调度器重新核对持久状态，只有停止意图已提交才能按撤回结算。写出首字节后必须写完整帧。已发出的 `submit` 在同一会话的 `stop` 之前完成接收判定。若发生超时则先核对，不能把未知状态当成 `absent`。TypeScript 在停止时查原提交。

- `queued` 时调用 `s.abort(ctx)`。若返回 `already_placed`，重新读取当前状态。
- `placed` 时核对 `pi.live.run.inputs` 只包含目标提交，阻止下一次派发，再调用 `c.abort(ctx)`。不匹配时返回 `not_current`，Rust 重新核对。禁止跨工作执行会话级停止。
- 上一轮已结束时返回 `settled`，由 Rust 查回原终态。确认原提交不存在时返回 `absent`。状态映射见[两份存储之间的恢复](storage.md#两份存储之间的恢复)。

## 执行进程发起的调用与事件

| 类型 | 处理规则 |
| --- | --- |
| `settled` 调用 | 按提交读取最终 Entry。Rust 保存可见正文或持久对象引用及工作状态后才回执。回执丢失可重报。冲突时保留已存结果并隔离异常工作 |
| `approval` 调用 | 在等待外部决定前登记操作，Rust 持久化后回应。这个回应只表示登记完成。批准或拒绝由独立的 `signal` 投递 |
| `permit`、`release` 调用 | 每次实际调用模型或工具前申请名额。同一代次内按 `attemptId` 去重，按 `permitId` 幂等归还。未获名额时遵守退避，不能占着其他无关名额等待 |
| `progress` 事件 | 正文为当前完整快照。只保留该工作最新待发版本，超大快照可跳过。终态必须完整可取 |
| `wake` 事件 | Rust 更新该 Session 的活动状态和最近期限。旧进程异常退出时根据 `needs_check` 恢复。正式关闭另有持久交接，不能依赖这一帧恰好送达 |

## 背压和异常

同一通道支持双向调用。读循环只做限长、解析和路由。耗时调用由有界任务处理，不得在读循环、Rust 写事务或 Pi 的同步观察回调里等待另一端响应。即使某个工作正在等待审批、模型或资源配额，双方仍要能处理响应、停止和退出。

首版采用[队列与并发预算](supervisor.md#工作准入)。对已生成的字节和待序列化对象都要计费。普通调用满载时返回 `busy`，新工作留在业务库中。为响应和控制请求预留独立容量。进度只能合并或跳过，结算、审批和停止不能静默丢弃。控制通道也长期阻塞时，断开并按原工作恢复。

文件只传受授权的版本引用。超出帧预算的最终正文由执行进程按块写到专用临时目录，完成后发送 `objectId` 和字节数。Rust 按当前 Session 与代次核对来源、大小及配额，导入持久对象后再提交业务记录。跨进程恢复时临时文件缺失可从原答案 Entry 重新导出。禁止将调用者给出的任意路径当作文件引用。

| 错误 | 宿主动作 |
| --- | --- |
| `busy`、`unavailable` | 按工作编号退避，先查询之前的操作是否已生效 |
| `stale_epoch` | 丢弃旧代次请求，检查当前所有权。禁止从旧管道取结果覆盖新状态 |
| `storage_error`、`blocked`、`conflict` | 保留原记录和待核对标记，明确阻塞原因。无法确认提交时禁止换编号再提交 |
| `invalid`、`too_large`、`unauthorized`、`incompatible` | 修正参数、容量、权限或版本。禁止用相同输入无限重试 |
| 超时、EOF、异常退出 | 结束这次 IPC 调用。业务工作保持原状态，按[故障恢复](supervisor.md#故障恢复)核对 |
