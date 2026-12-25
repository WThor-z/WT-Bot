# Pi Durable 执行引擎 · 从 submit 到最终回答

[开发文档](README.md) · [接口指南](pi-durable.md) · [Runtime 架构](runtime.md) · [Pi v1.10.0](https://github.com/earendil-works/pi/tree/v1.10.0/packages/durable) · Node.js 26.5.0

提交问题后，为什么拿到了 ID 却还没有回答？`Submission.id` 指向用户提交的问题，`pi.live.run.taskId` 指向当前的生成任务。一次提问可能先后触发几个任务，等结果时要一直追踪原来的提交。

下文用「第八页讲了什么？」走两遍。第一遍直接回答，第二遍先调用 `read_page` 再回答。两次都使用真实的 Harness、调度器和 SQLite，模型输出由 faux provider 指定，教材内容是虚构的。工具调用只用于演示 Pi 的行为。WT-Bot 私聊的实际配置见 [session.ts](../runtime/worker/src/session.ts)，回归用例见 [worker.test.mjs](../runtime/worker/test/worker.test.mjs)。

## 先看调用者会得到什么

```ts
const s = await c.submit({ type: "input", content: "第八页讲了什么？", requestId: "q1" }, ctx)
const end = await s.wait(ctx)
if (end.type === "input" && end.status === "done") {
  const entry = await c.commit(tx => tx.entry(AssistantEntry, end.answer), ctx)
  console.log(entry?.model?.[0]?.content)
}
```

带工具的那次运行里，`submit` 返回了编号为 8 的 [Submission](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/types.ts#L139-L145)。`wait` 返回以下记录。

```json
{ "conversationId": 1, "requestId": "q1", "type": "input", "id": 8, "status": "done", "entry": 7, "answer": 15 }
```

`entry: 7` 指向用户原话，`answer: 15` 指向模型回答。读取 15 才得到正文块「第八页介绍注意力机制。」。直接回答那次返回的 `answer` 是 11。为什么两次都能用同一段代码取答案？下面按源码走一遍。

## 1. 一笔事务接收输入

[ConversationImpl.submit](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/harness.ts#L133-L139) 把会话 ID 和草案交给 [Submissions.submit](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/submissions.ts#L65-L120)。它先通过 `#traced` 启用调度，再在 `Session.commitWith` 的回调内执行 `admitSubmission`。等这一笔成功提交后，才用返回的 ID 构造 `SubmissionHandle`。

[admitSubmission](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/submissions.ts#L221-L320) 依次检查以下条件。

- 有 `requestId` 就按会话和请求号查重。找到同类型的旧提交直接复用。类型不一致会抛错，同为 input 时不会核对正文。
- 读取 `pi.live.run` 判断是否繁忙。忙时可拒绝，或先写 `queued` 的提交与 `pi.inbox`，暂时没有对应的用户 Entry。空闲但仍有积压时，先把新输入放在队尾，再选择本轮要处理的条目。
- 本次会话空闲且队列为空，走[最后五行](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/submissions.ts#L315-L319)。[appendInput](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/inbox.ts#L125-L136) 写出 `pi.user #7`，`createSubmission` 创建 `#8 placed`，随后 [startRun](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1342-L1372) 创建 `pi.generation #9` 并设置 `pi.live.run`。

```text
同一个存储提交 seq 2
  Entry       #7    pi.user   “第八页讲了什么？”
  Submission  #8    placed    entry=7, requestId=q1
  Task        #9    pending   checkpoint={phase:"prepare", attempt:1}
  pi.live.run       {taskId:9, inputs:[8], turns:0, first:7}
```

`inputs` 存放提交 ID，`first` 指向这次 run 起始的历史记录。`turns` 在进入工具轮时增加。此处的 run 是一组持续到回答结束的工作，状态保存在 `pi.live` 中。可核对 [Tx.createTask](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/session/transaction.ts#L498-L527)、[Session.#runCommit](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/session/session.ts#L1079-L1161) 和 [Writer 写入存储](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/session/writer.ts#L171-L192)。

这笔事务把用户输入和下一步要做的事一起存下来了。即使接收完成后还没发起模型请求，重新打开同一份存储并恢复调度时也能找到任务。对照 [TaskScheduler 恢复入口](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L484-L534)。

## 2. 谁真正开始执行模型任务

`HarnessImpl` 初始化时[组装了 TaskScheduler、Submissions 和 ConversationViews](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/harness.ts#L241-L278)。它们都关心同一份 Session 的变化，分别负责推进任务、通知等待者、更新会话视图。

```text
Session 发布已保存的提交
  → TaskScheduler.#observe → #track 更新任务索引
  → #kick → queueMicrotask → #drain
  → #reserve 选出可运行任务，提交 running 状态
  → #start → #run → 按 checkpoint.phase 找到阶段处理函数
```

[调度器跟踪提交](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L817-L910)，[排入微任务并选择工作](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L1948-L1983)，[按任务定义和版本取得执行权](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L2032-L2052)。核心分派在 [scheduler.ts 第 2344 行](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L2322-L2350)。`pi.generation` 是[内置任务](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/registry.ts#L1-L22)，初始阶段是 `prepare`。

理解这个循环就能解释恢复。阶段处理函数通过 [runtime.commit](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L2837-L2853) 同时提交业务变更和下一个任务状态。`running` 可以继续下一阶段，`waiting` 把依赖任务 ID 和恢复位置存下来，`sleeping` 等时间或信号，`terminal` 表示任务结束。等工具时，无需让原来的 JavaScript 调用栈一直悬在那里。模型请求和工具执行都发生在接收输入的事务之外。

## 3. prepare 准备什么，request 又读什么

[GenerationTask.prepare](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L184-L288) 读取这个会话实际生效的 agent、模型和设置，检查最后一条非 system 消息是否是用户输入或工具结果。随后渲染提示词片段，计算工具声明的变化，并检查是否需要压缩上下文。

这次有工具和指令，所以 [planSystemEntry](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/prompt.ts#L70-L92) 生成 `pi.system #10`。普通情况下，提示词和工具都没变化就无需再追加。重置或压缩后的基线另行处理。`prepare` 保存 `phase: "request"`，连同模型、思考等级、流式设置、尝试次数以及 `cutoff: 10`。

[request](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L289-L327) 按 `cutoff` 读取截至这条 Entry 的上下文。这样本次请求的历史范围就确定了。模型消息和原始历史有三处值得对照。

1. 最初落盘顺序是 `pi.user → pi.system`。第一次模型实际收到的角色顺序是 `system → user`。[leadWithSystem](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/context.ts#L263-L280) 在满足条件时把首个系统消息提到前面。
2. [deriveRange](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/context.ts#L198-L209) 会应用历史编辑，计算当前有效范围。贡献给模型的消息还要过滤掉以 aborted、error、deferred 结束的 assistant 记录。
3. [orderToolResults](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/context.ts#L344-L370) 按调用 ID 匹配工具结果，按调用顺序紧跟对应的 assistant 消息。即使工具完成顺序不同，模型也能收到配对的调用与结果。

接下来 `beforeRequest` 可以调整本次消息。`streamResponse` 调用 `runtime.models.streamSimple`，[pi-ai](https://github.com/earendil-works/pi/blob/v1.10.0/packages/ai/src/models.ts#L958-L970) 负责选择 provider、应用认证和发起流式调用。若 provider 调用 `onPayload`，还可通过 `beforeProviderRequest` 调整请求体。

## 4. 模型流怎么变成画面上的字

[streamResponse](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L753-L825) 同时处理两件事。它从事件流收集中间内容，用 [PartialChanges](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/partial-changes.ts#L34-L65) 记录增量，限频更新 `pi.live.generation.message`。消费完事件后，`events.result()` 给出一次模型调用的终态消息。退出前取消定时器、等正在提交的更新结束，防止迟到的局部内容覆盖最终结果。

[ConversationViews](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/view.ts#L145-L161) 在内存采用新状态时就能更新，因此 `c.watch(ctx)` 可以先看到进度。`h.observeCommits` 只观察已保存的事务。[默认配置](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/agent.ts#L37-L41) 以 100 ms 为正文更新间隔，进度可[延后保存](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/live.ts#L257-L262)，默认期限约 1 秒。有其他提交访问该文档时可以更早一起写入。

本次第二个模型请求期间，watch 先后读到「第八页介」「第八页介绍注意力」。最终 Entry 才有「第八页介绍注意力机制。」。三次看到的是同一段文字的不同阶段。直接渲染快照时替换内容即可。短回复甚至可能在第一次刷新前就已完成。

## 5. 什么时候继续调工具，什么时候可以返回

[classify](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L827-L924) 根据模型终态选择下一步。普通响应先过 `afterResponse`，然后检查 `stopReason` 和内容块。

| 条件 | 后续动作 |
| --- | --- |
| `toolUse` 且有 toolCall | `startToolRound` 创建工具任务 |
| `stop`、`length`，或没有实际 toolCall 的 `toolUse` | 进入 `answer`。达到长度上限仍可能得到 done，展示时应保留截断信息 |
| `deferred` 且附带句柄 | 保存句柄和下次查询时间，睡眠后进入 poll |
| 上下文溢出 | 若允许压缩且存在可压缩范围，等待压缩再 prepare |
| 其他错误 | 符合策略则退避重试，失败时写 unanswered 并记录原因 |

如果直接回答，可以跳到第 7 节。这次第一轮响应要求读页，`pi.assistant #11` 的内容是 `read_page({page:"8"})`。此时 `#8` 依然是 placed。

## 6. 工具返回后，谁继续回答

**发起调用。** [startToolRound](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1162-L1208) 在同一次提交中保存 `#11`，创建归属 `#9` 的子任务 `pi.tool #12`，更新 `pi.live.tools` 和 `run.turns`，让 `#9` 进入 `waiting`。检查点是 `tools`，等待策略为 `allSettled`。默认支持并行，全局或本轮任意一个已提供的工具要求串行时，剩余调用留在 pending 列表。

**执行工具。** [ToolTask.call](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/tool.ts#L186-L235) 查找工具并校验参数，执行 `beforeTool`，可拦截、改参或等待审批。通过后再校验，先[保存执行意图](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/tool.ts#L393-L411)，再[调用工具的 execute](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/tool.ts#L641-L688)。这里有个源码细节，正常路径在 `call` 里直接调用 `run`。存下的 `phase: "execute"` 是[中断后的恢复入口](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/tool.ts#L263-L293)，只有原记录和当前工具都允许安全重放才会重新执行。

**写回结果。** 普通模型工具调用经过 `afterTool`，由 [settle](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/tool.ts#L1273-L1320) 写 `pi.tool-result #13`，标记工具任务结束。[调度器](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/scheduler.ts#L1494-L1518) 将等它的 `#9` 放回候选集合，`#9` 从 [tools 阶段](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L366-L385) 接着执行。

**交给下一次生成。** [finishToolRound](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1215-L1233) 处理 `afterTools`。本次没有要求终止、没有达到工具轮上限，也没有 reset。[endToolRound](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1293-L1326) 处理可插入的消息，创建新生成任务 `#14`，调用 [handOver](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1369-L1372) 更新 `run.taskId`，原任务 `#9` 结束。

```text
工具前   run = { taskId:  9, inputs: [8], turns: 0, first: 7 }
等待中   run = { taskId:  9, inputs: [8], turns: 1, first: 7 }
交接后   run = { taskId: 14, inputs: [8], turns: 1, first: 7 }
```

`#14` 从 prepare 开始。这次指令和工具没有变化，`cutoff` 就是 `#13`。第二次实际传给模型的是 `system → user → assistant(toolCall) → toolResult`。模型这次有了读页结果。

## 7. 回答怎样送回最初的调用者

[answer](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L933-L967) 先询问 `onYield`。扩展可以要求继续工作或安排审核任务。若回答可以采用，普通路径由 [concludeAnswer](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L973-L1002) 和 [endRun](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/live.ts#L317-L344) 完成最后一笔写入。

- 通过 [appendAssistant](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1333-L1340) 记录用量和答案 `pi.assistant #15`。
- 遍历 `run.inputs`，为每个提交执行 `tx.settleSubmission(id, {status:"done", answer:15})`。本次只有 `#8`。
- 清理当前运行的临时状态，结束 `#14`。若队列中还有用户输入，下一次 run 可以在同一笔提交里启动。

为什么不怕回答先于 `wait` 到达？[Submissions.wait](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/submissions.ts#L134-L146) 在 Session 的同一条操作队列上查状态并登记等待者。已结束就直接返回记录，还在执行就按提交 ID 登记。Session [发布存储结果](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/session/session.ts#L1363-L1385) 时，[Submissions.#observe](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/submissions.ts#L164-L171) 找到已结算的提交并唤醒对应等待者。这个机制无需轮询最后一条消息。

## 实际执行记录

下表取自一次全新 SQLite 的 `observeCommits`，省略了初始化和部分文档字段。`seq` 是存储提交序号，与 Entry、Task、Submission 各自的 ID 区分开。每行同一个 seq 内的变化一起生效，[数组顺序不保证执行先后](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/types.ts#L1005-L1014)。序号、更新次数和 ID 都是样例值。

| seq | 本次写入或变化 | 用户提交 #8 |
| --- | --- | --- |
| 2 | 用户 #7、提交 #8、生成 #9 和 run 一起保存 | placed |
| 3 | #9 running / prepare | placed |
| 4 | 系统记录 #10，#9 running / request，cutoff 10 | placed |
| 5 | 模型 #11 请求工具，#9 waiting / tools，创建工具 #12 | placed |
| 6–7 | #12 running / call，随后保存 execute 检查点 | placed |
| 8 | 工具结果 #13，#12 terminal | placed |
| 9 | #9 running / tools | placed |
| 10 | #9 terminal，#14 pending / prepare，run 转给 #14 | placed |
| 11–12 | #14 running / prepare，随后 request，cutoff 13 | placed |
| 13 | 答案 #15、#8 done、#14 terminal，清理 run | done，answer 15 |

对照组只改了模拟模型的输出，让它直接回答。两条路径的 seq 2–4 相同，直接回答在 seq 5 就写入 `pi.assistant #11` 与 `#8 done`。两组都能在再次发送相同请求号时取回原结果。

## 四个值得对照的分支

以下每项都从新数据库开始，编号只在各自运行中有效。用相同的 v1.10.0 发布包另行验证。

1. **工具期间连续发两条。** 先发普通追问「下一页呢？」得到 #13，再发 `steer`「只说一句话。」得到 #14。两条最初都 queued。工具结束时，[postTools](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/inbox.ts#L73-L123) 选中 #14，第二次生成的输入为 [8,14]，它们共享答案 #18。#13 留到 final 才进入下一次 run，答案是 #21。仅追踪最后一个任务或最后一条消息都会丢失这种对应关系。
2. **工具抛错。** 模拟读页函数抛异常，工具任务 failed，Pi 把错误写入工具结果。第二次模型调用读到了错误，按预设回答「读取失败。」，原提交仍为 done。业务操作是否成功，要单独核对。
3. **限制 `maxTurns: 1`。** 第一次读页成功后，生成任务以 completed 结束，但输入变成 `unanswered / turn_limit`，没有第二次模型调用。[限制判断](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1293-L1311) 看的是累计工具轮数。
4. **等待收尾。** 用一个人为暂停的 `afterRun` 钩子验证，[holdRun](https://github.com/earendil-works/pi/blob/v1.10.0/packages/durable/src/harness/generation.ts#L1041-L1058) 已使提交 done，`s.wait` 也已返回，但 `pi.live.run.afterRun` 还存在。此时会话仍忙。要等会话的普通工作全部结束，使用 `c.waitForIdle(ctx)`。

WT-Bot 在 Rust 服务中区分设备请求号、工作编号、Pi 提交号和答案 Entry ID。TypeScript 进程用 `watch` 取得当前进度，用提交的最终记录关联答案。若 Rust 尚未记下 Pi 提交号，可由执行进程在原存储中用 `tx.submissionByRequest(c.id, requestId)` 重查。这里使用派发时的 Pi 请求号。详见[身份与存储](runtime.md#身份与存储)。
