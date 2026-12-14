# WT-Bot 贡献指南

当前可运行的模块是 `android/`。使用 Kotlin 和 Jetpack Compose。客户端通过 `SampleContent` 提供本地回复，开发和测试无需网络服务或模型凭据。

## 从哪里开始

生产代码位于 `android/app/src/main/java/dev/wthor/wtbot/`。

| 改动范围 | 主要入口 |
| --- | --- |
| 消息、草稿、发送队列、引用来源 | `Workspace.kt` |
| 加载与保存、旧数据迁移、附件副本 | `MainActivity.kt`、`WorkspaceStorage.kt`、`LocalFiles.kt` |
| 导航、抽屉、搜索和返回栈 | `BotApp.kt`、`DrawerGesture.kt`、`Drawer.kt`、`Details.kt` |
| 消息布局、文本选择、输入法 | `ChatScreen.kt`、`RichText.kt`、`Composer.kt` |
| 消息操作、文件预览、音频播放 | `Actions.kt`、`Documents.kt`、`Voice.kt` |

## 修改时要保留的行为

- 用联系人 ID 定位私聊。从搜索、侧栏或群成员进入同一 Bot 时复用原会话。群聊的草稿和阅读位置独立保存。
- 区分主动切换会话和临时跳转。查看群成员、搜索结果或引用后，返回应恢复来处和阅读位置。
- 区分正在编辑的草稿、已排队的消息和正在显示的回复。停止回复不能清空草稿。用户上翻后，新内容不能把阅读位置拉回底部。
- 编辑时保留光标、选区和输入法组字状态。键盘收起时输入栏同步折叠，换行、附件和引用仍需可见。
- 引用使用原消息 ID、选区、文件标识或版本定位。来源已删除时保留摘录，避免按相似文字或同名文件猜测。
- 修改持久化格式时检查旧数据解码与迁移。清理附件只处理应用私有目录中不再被引用的副本，保留用户的原文件。

## 验证改动

在 `android/` 下执行与改动相关的检查。

```sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleDebugAndroidTest
```

状态和迁移用例放在 `app/src/test/`，界面与手势用例放在 `app/src/androidTest/`。改交互时，在专用模拟器上运行 `./gradlew connectedDebugAndroidTest`。测试会重置调试包的会话。输入法与动画改动还需实际操作，记录设备、输入法和复现步骤。

提交时说明行为变化、已运行的检查和未验证的部分。使用虚构数据复现问题。不要提交签名文件、令牌、私人会话、构建产物或个人调研笔记。
