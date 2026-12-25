# WT-Bot

我们希望每个人都有自己的 Bot。你们聊得越久，它越懂你。你可以随时找它私聊，也可以邀请它和朋友一起玩。

[产品路线图](docs/roadmap.md) · [产品方向](docs/product.md) · [Bot 的记忆与成长](docs/bot-growth.md) · [开发文档](docs/README.md)

0.6.2 预览版支持多个 Bot 各自的固定私聊，分别保留聊天记录、草稿和阅读位置。跨话题长期记忆和邀请朋友一起聊天仍在设计中。

**在 Android 上[扫码配对个人电脑](docs/runtime/mobile.md)，就能与桌面 Bot 进行文字私聊。** 配对后，手机可以收发消息、实时查看回复、停止生成和查阅历史。电脑额外授权后还可以[新建 Bot、修改系统提示词和切换模型](docs/runtime/bots.md)。Android 自带的离线会话使用预设回复。本地会话、群聊、草稿和文件仍留在设备上。只有桌面服务需要模型凭据。

手机在家可[直连电脑](docs/runtime/mobile.md)，出门可用[自托管 WSS 中继](docs/runtime/relay.md)或[已有私网](docs/runtime/remote-access.md)。一个中继可以服务多台独立电脑，各自使用单独的注册密钥，手机只与自己的电脑配对。开启双路配对后，直连不可达时手机会通过中继连接同一台电脑。

[桌面 Runtime](docs/runtime.md) 采用 **Rust + TypeScript**。Rust 服务在个人电脑上常驻，管理连接、持久化和调度。TypeScript 在按需启动的 Node.js 进程中运行 Pi Durable 和 pi-ai。现在可以在 Linux 上用[本机命令行](runtime/README.md)发送文字、订阅回复、停止任务和读取历史。

![Android 离线会话中的文件预览与输入栏](docs/images/chat.webp)

## 桌面启动与手机配对

**Windows x64** 用户请完整解压[Windows 预览包](runtime/windows/README.md)，双击 `WT-Bot.exe`，输入中继邀请码和自己的 DeepSeek API Key。电脑连接后为自己的手机生成配对二维码。保持窗口打开，可以最小化。

**Linux** 用户收到中继邀请码后可以在桌面点击[接入中继](docs/runtime/relay.md#收到中继邀请码)，核对地址并完成注册。

安装 [Linux 桌面版](runtime/desktop/README.md)后，从应用菜单打开 **WT-Bot Runtime**。点击「打开安卓安装包目录」取得配套 APK。在电脑上生成配对二维码，手机打开「设置 → 桌面 Runtime → 扫描二维码」。关闭桌面窗口后服务仍可接收消息。展开系统托盘，点击绿色的 WT-Bot 气泡即可重新打开窗口。

## Android 快速开始

准备 JDK（已验证 JDK 25）、Android SDK 36 和一台 Android 9 或更高版本的设备或模拟器。从仓库根目录执行以下命令。

```sh
cd android
./gradlew installDebug
```

从设备上打开 **WT-Bot**。也可以用 Android Studio 打开 `android/`，选择 `app` 运行。命令行环境配置和 Windows 命令见 [Android 开发指南](android/README.md)。

## Android 已有功能

| 场景 | 操作 |
| --- | --- |
| 使用桌面 Bot | 从侧栏进入「设置 → 桌面 Runtime」，扫描电脑生成的二维码或粘贴配对码，核对后点「配对电脑」。 |
| 更换桌面 Bot 头像 | 已授权管理的设备打开私聊，点右上角「…」再点大头像。[选照片、拍照或使用文字和 emoji](docs/runtime/bots.md#图片头像)，确认后点「保存」。 |
| 检查消息状态 | 正常发送不弹提示。消息旁的小钟表示等待确认，红色重试按钮会沿用原请求。长按回复可看耗时和已提供的用量。 |
| 锁屏后继续收回复 | 在「设置 → 桌面 Runtime」开启[后台连接](docs/runtime/mobile.md#后台连接)并允许通知。可从通知栏停止后台同步，电脑会继续处理已收到的消息。 |
| 边读边追问 | 回复过程中可以上翻、输入下一句、停止回复，或把追问加入队列。待发的消息可以编辑和撤回。 |

## 参与开发

- [开发文档](docs/README.md)收录产品约定、Android 交互、桌面架构、资源管理和 Pi Durable 接口参考。
- [桌面 Runtime 开发指南](runtime/README.md)包含构建、启动、命令行、数据恢复和内存采样。
- [Android 开发指南](android/README.md)包含构建变体、测试命令和数据存储说明。
- [会话状态](android/app/src/main/java/dev/wthor/wtbot/Workspace.kt)负责发送、排队和恢复。
- 报告问题时，请附上 Android 版本、复现步骤、预期和实际结果。输入问题请注明输入法，手势问题请注明系统导航方式。截图和录屏请隐去私人内容。
