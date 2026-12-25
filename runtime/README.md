# WT-Bot 桌面 Runtime

[项目首页](../README.md) · [开发文档](../docs/README.md) · [架构](../docs/runtime.md) · [资源与实测](../docs/runtime-resources.md)

当前可以在 Linux 上通过命令行创建 Bot、发送私聊文本、订阅回复、停止指定工作和分页读历史。Rust 常驻服务拥有业务数据和调度权，按需启动一个 Node.js 子进程。TypeScript 用 Pi Durable 为每个 Bot 维护独立的 SQLite 会话。没有任务时，只查历史或列出 Bot 都不会启动 Node.js。

[原生 Windows x64 预览版](windows/README.md)由 Rust Win32 窗口管理本机服务，随包提供 Windows Node.js 和 Android APK。窗口关闭后服务停止。

以下命令面向 Linux，默认只监听用户私有目录内的 Unix socket。需要连接 Android 时，使用 `serve --listen <IP:端口>` 开启 TLS，再由本机终端生成配对码。完整步骤见[设备配对与私聊同步](../docs/runtime/mobile.md)。手机获得额外授权后可以[新建或编辑 Bot](../docs/runtime/bots.md)。跨网可以复用[已有私网](../docs/runtime/remote-access.md)，或配置[自托管 WSS 中继](../docs/runtime/relay.md)。后者在桌面使用 `serve --relay`，可单独启用，也可配合 `--listen` 使用。当前桌面服务尚未接入多人话题、后台任务、附件、工具和审批。

[桌面窗口与安装包](desktop/README.md)提供可点击的启动入口、服务状态、手机配对和配套 APK。窗口通过本机控制套接字读取 Rust 服务状态，关闭窗口不会结束服务。已从桌面启动时，可以直接运行下方命令行客户端，无需再次启动 `serve`。

## 构建和启动

只部署共享中继时，在仓库根目录执行 `runtime/deploy/bundle-relay` 即可，无需安装 Node.js。服务器安装和密钥分发见[共享中继部署](../docs/runtime/relay.md)。

使用带 C 编译器的 Linux 开发环境。本机验证版本为 Rust 1.100.0、Node.js 26.5.0 和 npm 11.17.0。Cargo 编译内置的 SQLite，TypeScript 依赖锁定在 [package-lock.json](worker/package-lock.json)。从仓库根目录执行以下命令。

```sh
cd runtime
npm --prefix worker ci --ignore-scripts
npm --prefix worker run build
cargo build --release --locked
./target/release/wtbot-runtime serve
```

如果要使用本机 Pi 配置中的模型，按[选择 Pi 模型](../docs/runtime/pi-model.md)设置服务端的 `WTBOT_PI_MODEL`，再以 `--provider pi:供应商名 --model 模型ID` 创建 Bot。

使用官方 DeepSeek 入口时，通过启动服务的环境提供 `DEEPSEEK_API_KEY`。密钥只需提供给 `serve`，配置记录中保存凭据名称。当前默认使用 DeepSeek 的 `deepseek-flash`。正常发送会把消息和所需上下文交给模型服务，可能产生费用。缺少凭据时仍能启动、读取历史和在本机预建官方 DeepSeek Bot。编辑和手机新建时需要选择桌面已启用的模型。新消息如果在提交前因缺少凭据失败，会保留 `failed / unauthorized` 记录。配置好密钥后重启服务，再以新请求发送。

服务在前台运行。另开一个终端，进入同一个 `runtime/` 目录使用命令行。

```sh
bot=./target/release/wtbot-runtime
"$bot" status
"$bot" create reader --instructions '用中文回答，并注明推断所依据的原文。'
"$bot" ask reader '请说明 SQLite 的 WAL 有什么作用。'
"$bot" history reader --limit 10
```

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
