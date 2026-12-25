# WT-Bot Android 开发指南

[项目首页](../README.md) · [交互与会话状态](../docs/android.md) · [代码与贡献指南](../AGENTS.md) · [应用构建配置](app/build.gradle.kts)

只想在手机上试用？[下载 WT-Bot](../README.md)就能打开本地会话。下面的步骤用于修改代码、安装调试版和跑测试。调试版有自己的数据目录，测试前请先看[本地数据](#本地数据)。

## 配置开发环境

用 Android Studio 打开本目录，或在此目录中运行 Gradle Wrapper。以下命令使用 `./gradlew`，Windows PowerShell 下改用 `.\gradlew.bat`。

- 编译与目标 SDK 为 36，最低运行版本为 Android 9（API 28）。
- 已验证的命令行环境为 JDK 25、Android SDK Platform 36 和 Build Tools 36.0.0。Gradle 版本由 [Wrapper](gradle/wrapper/gradle-wrapper.properties) 固定。
- 设置 `ANDROID_HOME` 指向 Android SDK，或在本目录的 `local.properties` 中设置 `sdk.dir`。使用 `adb` 时，将 SDK 的 `platform-tools` 加入 `PATH`。
- 首次构建需要下载 Gradle 和依赖。本地会话无需服务端。使用桌面 Bot 时，按[配对指南](../docs/runtime/mobile.md)配置 Linux 服务。需要跨网时可用[自托管中继或双路配对](../docs/runtime/relay.md)。

## 构建与安装

```sh
# 确认设备已连接，安装调试版
adb devices
./gradlew installDebug

# 仅生成 APK，无需连接设备
./gradlew assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。要检查 R8 和资源压缩后的行为，可以按 GitHub 发布包的方式构建。

```sh
./gradlew -PsideBySide assemblePreview
adb install -r app/build/outputs/apk/preview/app-preview.apk
```

| 用途 | 构建任务 | 应用 ID |
| --- | --- | --- |
| 调试和设备测试 | `assembleDebug` | `dev.wthor.wtbot.debug` |
| GitHub 发布包 | `-PsideBySide assemblePreview` | `dev.wthor.wtbot.preview` |
| 不带后缀的本地构建 | `assemblePreview` | `dev.wthor.wtbot` |

发布包沿用 0.6.2 的应用 ID 和本机调试签名，以便覆盖升级。应用名称为 WT-Bot。不同应用 ID 的数据彼此隔离。覆盖安装需要匹配原签名，卸载会删除该应用的本地数据。

## 运行测试

```sh
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebugAndroidTest
```

[单元测试](app/src/test/java/dev/wthor/wtbot)覆盖会话状态、迁移、引用与手势判定。[设备测试](app/src/androidTest/java/dev/wthor/wtbot/ChatUiTest.kt)通过 Compose 操作应用，验证输入、导航、附件和页面重建。

**设备测试会重置调试版会话。** 使用专用模拟器，确保系统软键盘可弹出，再运行以下命令。

```sh
./gradlew connectedDebugAndroidTest
```

默认设备测试会跳过需要配对的联调用例，包括空闲断线重连。熄屏用例会在专用模拟器更改调试包通知权限、关闭并唤醒屏幕。配套脚本会创建隔离服务并传入一次性配对码，见[专用模拟器联调](../docs/runtime/mobile.md#专用模拟器联调)。[Bot 管理](../docs/runtime/bots.md)用例还需要单独的管理授权。扫码配对和拍照在用户点击后申请相机权限，拒绝后可粘贴配对码或从相册选图。

## 本地数据

应用在私有目录中用 `conversations.json` 保存会话，将导入的文件复制到 `attachments/`。单次最多导入 9 个文件，每个文件不超过 100 MiB。纯文本预览上限为 1 MiB。通过系统分享接收的内容单独暂存，选择接收方并确认后才会发送。

桌面私聊的近期历史、草稿和待确认请求随会话保存。配对凭据由 Android Keystore 加密，单独存入应用的 `noBackupFilesDir`。解除配对保留聊天缓存。

[Bot 图片头像](../docs/runtime/bots.md#图片头像)使用系统选图器或相机获取来源。编辑器只在内存保留缩放预览，裁剪完成后仅发送 256 × 256 JPEG。手机在私有缓存目录 `bot-avatars/` 按摘要缓存缩略图，系统可回收，聊天记录仅保存图片标识。

[存储层](app/src/main/java/dev/wthor/wtbot/WorkspaceStorage.kt)会按联系人合并旧会话，保留多份旧草稿及其附件和引用。[附件管理](app/src/main/java/dev/wthor/wtbot/LocalFiles.kt)只清理应用内的副本。修改序列化或文件清理逻辑时，建议先运行[迁移测试](app/src/test/java/dev/wthor/wtbot/UpgradeTest.kt)。
