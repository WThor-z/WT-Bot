# WT-Bot 桌面 Runtime

[项目首页](../README.md) · [开发文档](../docs/README.md) · [架构](../docs/runtime.md) · [资源与实测](../docs/runtime-resources.md)

要在手机上聊天，请看 [Windows 安装](windows/README.md)或 [Linux 安装](desktop/README.md)。要给已有 Bot 换服务或调采样参数，直接看[模型设置](../docs/models.md)。

下面用 Linux 命令行跑一轮私聊。Rust 服务接收消息，按需启动 Node.js，通过 Pi Durable 保存每个 Bot 的会话。只读历史时不需要启动模型进程。

## 构建和启动

需要 C 编译器、Rust、Node.js 26.5+ 和 npm。从仓库根目录运行。npm 会按照[锁文件](worker/package-lock.json)安装 Pi Durable 和 pi-ai。

```sh
cd runtime
npm --prefix worker ci --ignore-scripts
npm --prefix worker run build
cargo build --release --locked
```

**先跑一轮离线对话。** 下面的命令只用临时目录和回声模型，不需要密钥。第一个终端打印数据目录后保持运行。

```sh
data=$(mktemp -d)
echo "$data"
WTBOT_TEST_FAUX=1 ./target/release/wtbot-runtime --data-dir "$data" serve
```

另开终端进入同一个 `runtime/` 目录，填入刚才打印的目录。最后两条命令应分别显示「收到：你好」和这次对话的记录。

```sh
data='替换为第一个终端打印的目录'
bot=./target/release/wtbot-runtime
"$bot" --data-dir "$data" create reader --provider faux --model faux-1
"$bot" --data-dir "$data" ask reader '你好'
"$bot" --data-dir "$data" history reader --limit 10
```

**接入真实模型。** 在第二个终端运行下列命令，浏览器会打开[模型设置](../docs/models.md)。保存后，用 `models` 返回的完整 `provider` 和 `modelId` 创建另一个 Bot。给它发消息会将输入和必要的上下文交给供应商，可能产生费用。测试结束后按 Ctrl+C 停止服务，注意临时目录里也有保存的密钥。

```sh
node worker/dist/editor.js "$PWD/target/release/wtbot-runtime" "$data"
"$bot" --data-dir "$data" models
"$bot" --data-dir "$data" create live --provider '替换为 provider' --model '替换为 modelId'
```

长期使用时省略 `--data-dir` 使用默认目录。已从桌面窗口启动服务时可以直接运行客户端。还可以在启动服务前设置 `DEEPSEEK_API_KEY` 或[指定已有的 Pi 模型](../docs/runtime/pi-model.md)。本机可在没有密钥时预建官方 DeepSeek Bot，此时发送会失败。补好密钥后重启，再发一条新消息。

## 连接手机和常用命令

默认只监听私有目录里的 Unix socket。连接 Android 时请看[设备配对](../docs/runtime/mobile.md)和[管理 Bot](../docs/runtime/bots.md)。跨网可以用[已有私网](../docs/runtime/remote-access.md)或[自托管中继](../docs/runtime/relay.md)。只部署中继可在仓库根目录运行 `runtime/deploy/bundle-relay`，无需 Node.js。

`ask` 等待最终正文。需要先拿到持久回执或查看流式进度时，用 `send`，再将返回的 `workId` 交给 `watch`、`get` 或 `stop`。所有命令都支持 `--help`。

| 命令 | 行为 |
| --- | --- |
| `relay-init --dir DIR --host HOST` | 在中继服务器生成独立的证书和桌面注册密钥，要求使用新的私有目录 |
| `relay --dir DIR --bind IP:PORT` | 单独运行[共享中继](../docs/runtime/relay.md)，无需 Node 或模型凭据。可选的 `--behind-proxy` 只支持回环监听 |
| `relay-enroll [--replace]` | 从标准输入读取[中继邀请码](../docs/runtime/relay.md#收到中继邀请码)，为本机注册。重启服务后生效 |
| `serve --relay URL --relay-key-file FILE [--relay-cert DER]` | 电脑向中继发起 WSS 连接。使用自签证书时指定 `relay.der`，可与直连共用。用 `status` 检查 `relay.state` |
| `pair [--host HOST] [--relay] [--qr] [--manage-bots]` | 至少选择一条已启用的路径。可同时写入直连地址和备用中继，可选终端二维码与管理授权 |
| `devices`、`revoke DEVICE_ID` | 查看配对设备、撤销指定设备权限 |
| `status` | 查看 Node PID、当前打开的会话数和在途工作数。空闲回收后 PID 为 `null` |
| `list [--after ID]` | 按 Bot ID 升序返回最多 128 项。下一页使用上页最后一个 ID |
| `models`、`bot-catalog [--after ID]`、`get-bot BOT` | 查看启用的模型、分页目录或单个 Bot 的配置和版本。查看和编辑不启动 Node |
| `create BOT [--provider PROVIDER] [--model ID] [--instructions TEXT]` | 可选 `--display-name`、`--avatar` 和 `--thinking`。同一 ID、相同初始配置可重复创建。不同初始配置会报冲突 |
| `edit BOT --version N` | 指定要变更的创建选项，保留其他字段。先用 `get-bot` 核对基准版本。旧版冲突需重新比较 |
| `send BOT TEXT [--device ID] [--request-id ID] [--seq N]` | 写入业务库后返回回执。设备默认 `desktop`，未传请求号时自动分配。发生网络或进程中断时，使用事先指定的同一个请求号和相同内容重试 |
| `get WORK_ID` | 读取当前工作。尚未完成时同时返回阻塞原因和退避截止时间 |
| `watch WORK_ID` | 每行一条 JSON，包含状态或当前完整正文快照。进度允许合并或跳过，终态以持久化记录为准。关闭客户端只取消订阅 |
| `stop WORK_ID` | 尚在排队时直接撤回。在途时先记录停止意图，最终状态以原提交的执行结果为准 |
| `history BOT [--limit N] [--before POSITION]` | 按位置倒序，默认 20 条。下一页传本页最小位置。每页最多 128 条，配置、输入与回复的 JSON 总计最多 4 MiB |
| `retry BOT` | 修复缺失或损坏的原始会话文件后，让服务重新核对被隔离的私聊。它会重新检查身份及原提交，保留工作编号和所有历史 |

## 数据与恢复

桌面服务、窗口和 CLI 默认使用 `$XDG_DATA_HOME/wtbot`。变量未设置或不是绝对路径时使用 `$HOME/.local/share/wtbot`。若只有旧目录存在 `host.sqlite`，继续使用旧目录。两处都有数据库时优先使用 XDG 目录，不自动合并。请保持 systemd 用户服务、桌面窗口和终端的环境一致。可用 `--data-dir` 指定同一账户独占的目录，服务和命令行需使用同一路径。目录不存在时自动创建，已有目录须由当前用户拥有且不向其他账户开放。命令行中的正文可能进入 shell 历史。

- `host.sqlite` 保存 Bot 配置版本、收件序号、工作状态、最终可见回复和恢复标记。`sessions/<sessionId>/pi.sqlite` 保存对应的模型对话与任务。这些库包含聊天内容，备份时应停止服务并保留整个数据目录。
- `host.lock` 由主进程和子进程共同持有。用 Ctrl+C 或 SIGTERM 停止服务。新进程取得锁后按原工作号检查未确认提交，避免重复创建对话。外部模型在断线前可能已接收请求，无法据此保证模型提供方只计费一次。
- 默认用构建时的 `worker/dist/index.js`。部署到不同目录时保留 `worker/dist`、`worker/package.json` 和生产依赖，用 `serve --worker /path/to/worker/dist/index.js --node /path/to/node` 指定入口。
- 每个私聊只有一条在途工作。最多打开 4 份 Pi 存储，同一时间最多 3 次模型调用。默认空闲 300 秒后关闭会话，最后一个会话关闭时回收 Node。调试回收时间可使用 `serve --idle-seconds 5`。
- 业务库与 Pi 库分开提交。发现已绑定的文件缺失、会话身份变化或已接收的提交号不匹配时，服务会隔离对应私聊。保留现场并核对备份，避免删除数据库或自行更改提交号。具体状态见[存储与恢复](../docs/runtime/storage.md)。

## 开发与测试

在 `runtime/` 目录执行。测试使用临时数据目录和显式启用的离线模型，DeepSeek 适配器测试在本机截获请求。无需模型凭据。跨进程用例要求已经编译 TypeScript，因此完整测试使用 `--include-ignored`。

```sh
npm --prefix worker test
cargo fmt --all -- --check
cargo clippy --all-targets --locked -- -D warnings
cargo test --locked -- --include-ignored
```

发布构建完成后，用下列命令测量 4 个私聊、每轮 60 批、共 2 轮的内存占用。每个批次向每个 Bot 发送一条等长文本。脚本只使用独立临时目录，逐批输出 JSON，最后清理进程和测试数据。参数依次为每轮批数、并发私聊数和轮数。增大批数可保持同一进程连续工作，增大轮数可覆盖反复退出和重开。采样口径见[发布构建实测](../docs/runtime-resources.md#本机发布构建的短时测量)。

```sh
node worker/test/memory.ts 60 4 2 > /tmp/wtbot-memory.jsonl
```

真机连接方式与模拟器断网测试见[Android 配对与私聊同步](../docs/runtime/mobile.md)。持续运行测试见[配对连接的长时间测试](../docs/runtime-resources.md#配对连接的长时间测试)。

| 维护内容 | 代码 |
| --- | --- |
| 命令行、目录锁、本机连接与订阅 | [main.rs](src/main.rs)、[client.rs](src/client.rs) |
| 设备身份、凭据与手机 TLS 请求 | [mobile.rs](src/mobile.rs)、[storage.rs](src/mobile/storage.rs)、[network.rs](src/client/network.rs) |
| 模型目录、配置版本和并发编辑 | [client/bots.rs](src/client/bots.rs)、[store/bots.rs](src/store/bots.rs) |
| 业务库与迁移 | [db.rs](src/db.rs)、[store.rs](src/store.rs)、[001_host.sql](migrations/001_host.sql) |
| 会话复用、派发、停止、恢复和配额 | [host.rs](src/host.rs)、[dispatch.rs](src/host/dispatch.rs)、[callbacks.rs](src/host/callbacks.rs) |
| 子进程启动、协议校验和限流 | [worker.rs](src/worker.rs)、[protocol.rs](src/worker/protocol.rs)、[queue.rs](src/worker/queue.rs) |
| Pi 会话、模型与双向通信 | [session.ts](worker/src/session.ts)、[models.ts](worker/src/models.ts)、[pipe.ts](worker/src/pipe.ts) |
| 共享中继 | 先构建发布版与 Worker，在 `runtime/` 运行 [`node worker/test/shared-relay.ts`](worker/test/shared-relay.ts) 检查两台桌面与两个模拟手机的隔离、重连和撤权 |
| 故障恢复与资源回归 | [主机集成测试](tests/host.rs)、[执行进程测试](worker/test/worker.test.mjs)、[内存采样](worker/test/memory.ts) |
