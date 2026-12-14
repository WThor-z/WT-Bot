# WT-Bot

WT-Bot 是一个面向个人使用的 Bot 项目。每个 Bot 都有一段固定的私聊。你可以在群里和几个 Bot 讨论同一件事，点开其中一个的头像，接着上次的私聊往下说。

**当前版本提供可独立运行的 Android 客户端。** 会话、草稿、引用和文件保存在设备上。回复来自内置示例，无需账号或 API Key。桌面端计划在个人电脑上运行 Pi Durable，负责调用模型和工具。当前版本尚未接入桌面端。

![在 WT-Bot 中查看海边路线、展开输入栏并继续追问](docs/images/chat.webp)

## 快速开始

准备 JDK（已验证 JDK 25）、Android SDK 36 和一台 Android 9 或更高版本的设备或模拟器。项目使用 Kotlin、Jetpack Compose 和 Gradle Wrapper。

```sh
git clone https://github.com/WThor-z/WT-Bot.git
cd WT-Bot/android
./gradlew installDebug
```

从设备上打开 **WT-Bot**。也可以用 Android Studio 打开 `android/`，选择 `app` 运行。命令行环境配置和 Windows 命令见 [Android 开发指南](android/README.md)。

## 试一试

| 场景 | 操作 |
| --- | --- |
| 对照两版路线 | 在「小屿」的私聊里打开「海边散步指南」，切换版本，选中一站继续问。点引用可以回到对应版本。 |
| 听听不同意见 | 在聊天区向右滑，进入「周末计划」，发送「分别说说封面」。点成员头像进入私聊，按返回键回到群聊。 |
| 边读边追问 | 向「知页」发送「展开讲讲」。回复过程中可以上翻、输入下一句、停止回复，或把追问放入队列。排队的消息可以编辑和撤回。 |

向左滑可查看当前对话的文件、记忆和聊天记录。长按消息可以引用整条，也可以只选一段。切换对话后，每个会话分别保留草稿和阅读位置。

## 参与开发

- [Android 开发指南](android/README.md)包含构建变体、测试命令和数据存储说明。
- [会话状态](android/app/src/main/java/dev/wthor/wtbot/Workspace.kt)负责发送、排队和恢复。[示例会话](android/app/src/main/java/dev/wthor/wtbot/SampleContent.kt)定义了可复现的本地交互。
- 报告问题时，请附上 Android 版本、复现步骤、预期和实际结果。输入问题请注明输入法，手势问题请注明系统导航方式。截图和录屏请隐去私人内容。
