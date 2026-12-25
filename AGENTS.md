# WT-Bot 贡献指南

项目开发约定见 [docs/README.md](docs/README.md)。`android/` 是 Kotlin 和 Jetpack Compose 客户端，`runtime/` 是 Rust 与 TypeScript 桌面服务。两端可通过[设备配对](docs/runtime/mobile.md)进行文字私聊。Android 保留 `SampleContent` 本地会话，两端均支持无模型凭据的离线测试。

## 产品方向

设计和开发以[产品方向与设计取舍](docs/product.md)为准。阶段目标和验收场景见[产品路线图](docs/roadmap.md)。默认每人一个 Bot，在长期交流中逐渐懂得用户，保持稳定的人格。私聊有固定入口，话题可以邀请朋友和各自的 Bot 参与。让用户能管理长期记忆，保护私人交流的边界。

涉及人格、记忆和反思时，遵循 [Bot 的记忆与成长](docs/bot-growth.md)。用户简单定义初始性格，Bot 从真实的交流经历中逐渐形成自己的兴趣和判断。保留有依据的分歧，允许新证据改变观点，避免迎合、刻意反驳或虚构共同经历。

新增用户可见的功能前，用具体场景说明它改善了哪一次交流、用户要多管理什么。优先沿用私聊、话题和记忆。底层增加能力，不必同步增加用户要管理的 Agent 或界面入口。

## 桌面 Runtime

- 后续开发以长期运行的正式服务为主。Android 内置回复用于离线开发和回归测试，产品功能按真实的设备连接、执行和故障恢复路径设计。
- 首期接入每个 Bot 的独立私聊。数据模型、存储、IPC 和进程生命周期见 [Runtime 详细设计](docs/runtime.md#首期范围)。保留已有多 Bot 数据、Android 群聊交互和历史。多人话题与多 Bot 自动协作分开考虑。
- 采用 [Rust 常驻服务与 TypeScript 执行进程](docs/runtime.md)。Rust 管理设备、持久化、调度与进程生命周期。TypeScript 在 Node.js 中接入 Pi Durable 和 pi-ai。同一份 Pi 存储同时只有一个写入者。
- 按[资源管理约定](docs/runtime-resources.md)设计长期运行的服务。多个 Bot 共享按需启动的执行进程。给队列、缓存和并发设置上限，说明等待、断线和空闲时如何释放资源、恢复工作。
- 正式设计和接口参考维护在 `docs/`。区分设计约定、已实现行为和实测结果。仓库文档应能独立阅读。个人调研、外部参考仓库和一次性演示放在项目目录之外。

## 验证 Runtime 改动

从 `runtime/` 目录运行。跨进程测试使用独立临时目录和离线模型，不读取真实模型凭据。

```sh
npm --prefix worker ci --ignore-scripts
npm --prefix worker test
cargo fmt --all -- --check
cargo clippy --all-targets --locked -- -D warnings
cargo test --locked -- --include-ignored
```

改表结构或消息类型时同步 `docs/runtime/host.sql`、`docs/runtime/mobile.sql` 和 `docs/runtime/ipc-v1.ts` 中的对应定义，保留已有数据的迁移路径。修改调度、并发或缓存后复测[进程内存和回收](runtime/README.md#开发与测试)。保持当前用户的数据目录和模型凭据与自动化测试隔离。

## Android 代码入口

生产代码位于 `android/app/src/main/java/dev/wthor/wtbot/`。

| 改动范围 | 主要入口 |
| --- | --- |
| 桌面配对、凭据、传输与同步 | `DesktopPage.kt`、`RemoteClient.kt`、`RemoteWire.kt`、`RelayRoute.kt`、`RelayWire.kt`、`DesktopSync.kt`、`DesktopConnectionService.kt`、`DesktopChat.kt` |
| 扫码、Bot 目录、编辑与版本冲突 | `PairScanner.kt`、`BotManagement.kt`、`BotEditorPage.kt` |
| 头像选图、裁剪、缓存与显示 | `AvatarEditor.kt`、`AvatarPhotos.kt`、`Avatar.kt` |
| 消息、草稿、发送队列、引用来源 | `Workspace.kt` |
| 加载与保存、旧数据迁移、附件副本 | `MainActivity.kt`、`WorkspaceStorage.kt`、`LocalFiles.kt` |
| 导航、抽屉、搜索和返回栈 | `BotApp.kt`、`DrawerGesture.kt`、`Drawer.kt`、`Details.kt` |
| 消息布局、文本选择、输入法 | `ChatScreen.kt`、`RichText.kt`、`Composer.kt` |
| 消息操作、文件预览、音频播放 | `Actions.kt`、`Documents.kt`、`Voice.kt` |

## Android 修改时要保留的行为

- 桌面 Bot 用证书指纹与 Bot ID 识别。发送前把原设备、请求号和原文一起落盘。重连复用原请求，流式进度与持久历史分开。不要向桌面自动转发本地会话或群聊。
- 用联系人 ID 定位私聊。从搜索、侧栏或群成员进入同一 Bot 时复用原会话。群聊的草稿和阅读位置独立保存。
- 区分主动切换会话和临时跳转。查看群成员、搜索结果或引用后，返回应恢复来处和阅读位置。
- 区分正在编辑的草稿、已排队的消息和正在显示的回复。停止回复不能清空草稿。用户上翻后，新内容不能把阅读位置拉回底部。
- 桌面消息的普通回执不插入全宽提示。保持发送前后的气泡定位和换行，连接故障与已排队的追问分别处理。头像图片不进入会话快照、模型配置和执行进程。
- 编辑时保留光标、选区和输入法组字状态。键盘收起时输入栏同步折叠，换行、附件和引用仍需可见。
- 引用使用原消息 ID、选区、文件标识或版本定位。来源已删除时保留摘录，避免按相似文字或同名文件猜测。
- 修改持久化格式时检查旧数据解码与迁移。清理附件只处理应用私有目录中不再被引用的副本，保留用户的原文件。

## 验证 Android 改动

在 `android/` 下执行与改动相关的检查。

```sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleDebugAndroidTest
```

状态和迁移用例放在 `app/src/test/`，界面与手势用例放在 `app/src/androidTest/`。改交互时，在专用模拟器上运行 `./gradlew connectedDebugAndroidTest`。测试会重置调试包的会话。输入法与动画改动还需实际操作，记录设备、输入法和复现步骤。

涉及设备身份、传输、重试或消息同步的改动，另跑[专用模拟器联调](docs/runtime/mobile.md#专用模拟器联调)，分别覆盖直连和 `--relay`。默认设备测试不带配对码，会跳过五项联调。

## 提交改动

提交时说明行为变化、已运行的检查和未验证的部分。使用虚构数据复现问题。检查文档、截图和测试数据中的本机路径、设备信息、内部模型名及网络地址。不要提交签名文件、令牌、私人会话、构建产物或个人调研笔记。
