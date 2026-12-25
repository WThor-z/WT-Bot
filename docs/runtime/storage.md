# 私聊的数据模型与持久化

[Runtime 架构](../runtime.md) · [业务库建表 SQL](host.sql) · [IPC](ipc.md) · [进程管理](supervisor.md)

**消息已经发出，重启后却没看到回复，该查哪个库？** 先看 Rust 业务库里的[接收记录](#接收事务)。如果工作已经派发，再用提交号核对 [Pi 的执行结果](#两份存储之间的恢复)。手机读历史只查业务库，不会因此启动 Node.js。

每个 Bot 有一段固定私聊。[当前实现](../../runtime/src/store.rs)只处理文字。文件、独立工作和审批流程仍在设计中。

| 检查项 | 当前设置 |
| --- | --- |
| SQLite 写入 | 外键、WAL、`synchronous=FULL`。一个数据库线程，操作队列容量 32 |
| 等待中和执行中的工作 | 每个私聊 256 项，每台设备 1,024 项，主机共 4,096 项。查重和撤回不占新增额度 |
| 消息和历史 | 配置和输入各限 256 KiB JSON。每页最多 128 条，配置、输入和回复合计最多 4 MiB |
| 升级 | 依次执行[初始结构](../../runtime/migrations/001_host.sql)和[头像迁移](../../runtime/migrations/002_bot_avatars.sql)，测试将两者拼接后与文档 SQL 逐字核对 |

## 对象和归属

| 对象 | 归属 | 生命周期与关系 |
| --- | --- | --- |
| Bot | Rust 的 `bots`、`bot_versions` | 稳定联系人 ID。角色、模型、工具、工作区和凭据引用按版本保存。新工作取最新版本，在途工作固定版本，每次实际访问仍检查当前授权 |
| Discussion | Rust 的 `discussions` | 一段用户可见的私聊，按 `bot_id` 唯一。创建 Bot 时在同一事务中创建首版配置、私聊和主会话 |
| Session | Rust 的 `sessions` | 一条可跨进程恢复的执行路径。`chat` 是私聊的唯一主会话，`job` 为需要隔离的独立工作服务 |
| Work | Rust 的 `works` | 一条已接收输入从排队到结算的记录。私聊用户动作对应一个 `chat` 工作，派生的 `job` 工作关联父工作并使用独立 Session |
| Message | Rust 从 `works` 生成的可见记录 | `<workId>/user` 与 `<workId>/reply`。同一轮共享位置，先用户后回复。独立工作的运行日志不插入私聊 |
| Conversation、Submission | Pi 管理 | 一份存储的根 Conversation 承接输入。一次提交可以跨多轮模型和工具调用，按 `submissionId` 查终态 |
| Task | Pi 管理 | 生成、工具或压缩的可恢复执行单元。Rust 只在审批等需要定向操作时保存 `taskId`。任务切换不改变 Work 或 Message |

首期每台主机有一个业务库，每条执行路径有一份独立的 Pi SQLite。Rust 生成不含路径分隔符的随机 ID，TypeScript 根据固定数据根目录和 `sessionId` 定位存储。

```text
host.sqlite                         Rust 写入
sessions/<sessionId>/pi.sqlite      持有写入权的 TypeScript 进程经 Pi 写入
objects/<objectId>                  Rust 管理的文件与大段正文
```

Rust 的 Session 记录在关闭 Node.js 后继续存在。打开它时，TypeScript 创建对应的 Harness 和底层 Pi Session。一个进程可以同时管理多份存储，数量受[打开上限](supervisor.md#工作准入)约束。单独的数据库便于按会话关闭，代价是多份文件、连接与页缓存。空闲 Bot 不打开数据库。

`bot_versions.config_json`、`works.input_json` 和 `works.reply_json` 分别使用 [IPC 类型](ipc-v1.ts)中的 `Config`、`Input` 和 `Body`。Rust 写入前验证字段、长度、配置版本与引用归属。文件正文和模型密钥都不放进这些字段。成功回复同时保存模型结束原因，便于区分正常完成和长度截断。

如果工作可能长时间等待，Rust 在执行前就分配独立的 `job` Session，在同一笔事务中创建子工作并关联父工作。恢复时沿用子工作原来的 `workId`。已经在主会话内等待的工具仍属于原 Pi 任务，不能直接搬到另一份存储。遇到这种情况，依赖它的追问继续排队，界面显示当前等待原因。

## 首次打开与重开

1. Rust 在打开前递增该 Session 的 `epoch`，设置 `needs_check = 1`。首次打开时 `conversation_id` 为空。一个 Session 的全部命令只发往当前持有写入权的进程。
2. TypeScript 首次调用 `h.root(ctx, { agent, init })`，在 `init` 中把 `sessionId` 写入会话文档，和根会话一起提交。创建回执丢失时重新取根会话并核对文档，不重复创建。Rust 保存返回的 `conversationId` 后才允许第一条输入进入 Pi。
3. 已绑定的 Session 只允许重开原文件，用 `h.conversation(id, ctx)` 查原会话并核对文档。文件丢失、会话缺失、身份不符或版本不兼容时标记阻塞。禁止补建空库后把旧输入当成新问题执行。
4. 重开时安装兼容的模型和扩展。先读原工作提交，再决定是否 `resume()`。换模型时等上一轮及其收尾结束，在下一条新输入前用 `c.configure` 应用该工作的配置快照。恢复旧提交时不能套用排队中的新配置。

## 接收事务

发送端为本地待发消息保留稳定的 `requestId`。每台设备在每段讨论中都有从 1 开始的 `senderSeq`。[Android 协议](mobile.md)每个私聊只允许一个待确认请求。手机在首次发送前把设备 ID、请求号、原文和待确认状态一起落盘，序号由 Rust 在接收事务内分配。同号重试复用原记录。编辑或撤回尚未外发的追问不会消耗序号。本机 CLI 还支持显式指定序号。

Rust 校验当前设备和访问权限后，在一笔短写事务内按下列顺序处理。

1. 查 `(device_id, request_id)`。已存在时，核对讨论、序号和规范化输入。相同则返回原 `workId`、位置和最新状态，有差异则报冲突。比较时保留正文原值、引用选区和附件顺序，文件按 ID 与版本绑定。
2. 对新请求，从 `(discussion_id, device_id, sender_seq)` 索引查上次序号。若调用方显式传入了不连续的序号，拒绝本次接收。不同设备按主机成功接收的顺序合并。取消、审批走独立控制路径。
3. 核对 Bot 已启用、文件版本可用、工作和存储配额足够。递增讨论的 `revision`，以新值同时初始化工作的 `position` 和 `revision`。固定当前 Bot 配置版本，写入 `queued` 工作。队列本身就在业务库里。
4. 提交成功后，数据库线程负责通知调度器与订阅者。手机断线或中继取消请求不会取消已入队的写入及通知。提交成功后才向手机回执。数据库失败时回滚整笔变更。拒收不消耗主机侧序号。设备端保留未确认操作，先解决最早的缺口。

已外发的输入需要撤回时，Rust 按原请求号和序号串行处理。如果原请求还没到，收到撤回时按原始输入身份占用该序号，直接写入 `stopped` 并注明 `withdrawn`，不派发给 Pi。会话因对账问题被阻塞时也能记录撤回，原阻塞原因保持不变。这样即使旧请求迟到也只会查到撤回结果。已接收的请求则按下文的状态处理。修改后重新发送要分配新的请求号。

同号重试的检查排在序号和容量检查之前，已接收的工作即使队列已满也能查回。设备重装后重新配对并取得新设备身份。清理可见历史时要保留去重凭据和序号高水位，不能直接删除收件记录后重新接受过期重试。首版迁移未包含独立的历史清理与归档表。

## 派发与结算

在业务库中，一个 Session 同时最多有一个 `dispatching` 或 `admitted` 的工作。Rust 取该会话最早的排队项，取得容量并确认 Pi 可以接收新工作后再派发。所有状态更新在同一事务中检查原状态、递增讨论版本并更新工作版本。来自执行进程的写入还要核对当前 Session 和 `epoch`，避免旧回调在等待数据库时失效。事务期间不等待 IPC、网络或模型。

| 原状态 | 持久化动作 | 随后允许的操作 |
| --- | --- | --- |
| `queued` | 按队首位置和当前状态认领为 `dispatching` | 事务提交后才发 `submit`。未派发就撤回可直接写 `stopped`。若在打开会话时已明确模型配置或凭据无效，尚未提交的队首写 `failed` |
| `dispatching` | 收到 Pi 提交号后写 `admitted` 和 `submission_id` | 继续观察或恢复等待。若先收到终态，可在同一事务内直接结算并补齐提交号 |
| `admitted` | Pi 已持久接收，睡眠或等审批时仍保留此状态 | 释放对应运行配额。唤醒时接着处理原提交 |
| `done` | 保存提交号、答案 Entry ID、最终正文或对象引用、完成时间 | 返回原结果。等待执行会话收尾后再发下一条 |
| `stopped`、`failed` | 保存原因、完成时间。停止时可保存已确认的部分正文 | 返回明确的停止或失败状态。迟到进度和重复终态均不能改写结果 |

**停止是意图，执行结果仍由原提交决定。** 在途工作先写 `stop_requested = 1`，再向执行进程发送带 `workId` 的停止命令。若 Pi 已经答完，保存真实答案。只有确认尚未提交且旧派发不可能再到达，或 Pi 返回 `unanswered / aborted`，才能写入停止结果。其他 `unanswered` 记录为失败并保留具体原因。IPC 超时单独进入核对流程。

## 两份存储之间的恢复

Rust 把 `workId` 原样传作 Pi 的 `requestId`，在原 Session 里调用 `tx.submissionByRequest(conversationId, workId)`。恢复先取得独占写入权并处理旧管道上的未决操作，再按下表分流。

| Rust 记录 | Pi 记录 | 恢复动作 |
| --- | --- | --- |
| `dispatching` | 未找到，原库和绑定已确认 | 有停止意图就结束，其他情况用原工作编号、原输入和原配置提交 |
| `admitted` | 未找到或提交号与记录不一致 | 隔离该 Session，保留诊断信息，禁止自动重发 |
| 在途 | `queued` 或 `placed` | 补记原提交号。有停止意图优先处理，否则恢复调度并继续等待 |
| 在途 | `done` 或 `unanswered` | 从原提交读取终态。成功时按 `answer` 读取答案，在 Rust 库一次性补齐结果 |
| 已结算 | 重复结果 | 核对编号与内容后返回已有状态。冲突时保留原结果，记录 `terminal_conflict` 并隔离该会话 |

业务库采用单写入队列，每个连接启用外键。业务库的写入尾延迟需要在实际部署的文件系统上测量。Pi v1.10.0 的 Node SQLite 默认使用 WAL 和 NORMAL。两份库分别提交，进程退出恢复与整机掉电恢复要分开看待。[Pi 存储说明](../pi-durable.md#创建配置和恢复会话)

## 消息同步与查询

`position` 决定历史位置，只有第一次接收时赋值。`revision` 随持久状态变化而增加。终态和进度使用不同的版本空间。工作仍在执行时，手机按 `(epoch, seq)` 替换临时正文。收到持久终态后忽略该工作的所有临时正文。进度未落盘时重开可能回退到 Pi 最后保存的位置。

```sql
-- 读取最近一页私聊，下一页传回上页最小 position。
SELECT work_id, position, revision, input_json, state, reply_json, stop_reason, reason
FROM works
WHERE discussion_id = :discussion AND role = 'chat' AND position < :before
ORDER BY position DESC LIMIT :page_size;

-- 重连后按持久版本补齐变化。返回最新快照，允许跳过中间状态。
SELECT work_id, position, revision, input_json, state, reply_json, stop_reason, reason
FROM works
WHERE discussion_id = :discussion AND role = 'chat' AND revision > :after
ORDER BY revision LIMIT :page_size;
```

历史首屏使用无 `position` 上界的查询。增量游标在手机落盘后才推进，按最后一条实际处理的版本继续。仅当数据库确认后续没有可见行时，才可推进到同一读取快照中的讨论版本。跨页允许重复，按工作 ID 和版本合并。独立任务和审批分别按状态查询。页大小还要受总字节数限制，大对象返回引用。

## 审批与副作用

工具需要审批时，TypeScript 先在 Pi 中保存稳定的 `operationId` 和信号键。Rust 持久保存原工作、任务、操作参数、对象版本、权限范围与期限，确认后工具才进入等待。重复登记要核对原参数。批准、拒绝、修改和过期通过 `WHERE decision = 'pending'` 竞争，同一事务将 `delivery` 置为 `pending`。修改成功后旧操作作废，新要求使用新编号。

Rust 在投递前复查权限与有效期。记录 Pi 的 `delivered` 或经核对的 `duplicate` 后才标记 `confirmed`。任务已关闭时核对原结果。信号送达与外部写入完成分开处理。涉及外部写入的工具必须能按操作号查询业务回执，结果未知时进入人工核对，不随进程恢复盲目重放。
