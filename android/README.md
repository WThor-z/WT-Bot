# WT-Bot Android 开发指南

[项目首页](../README.md) · [代码与贡献指南](../AGENTS.md) · [应用构建配置](app/build.gradle.kts)

## 配置开发环境

用 Android Studio 打开本目录，或在此目录中运行 Gradle Wrapper。以下命令使用 `./gradlew`，Windows PowerShell 下改用 `.\gradlew.bat`。

- 编译与目标 SDK 为 36，最低运行版本为 Android 9（API 28）。
- 已验证的命令行环境为 JDK 25、Android SDK Platform 36 和 Build Tools 36.0.0。Gradle 版本由 [Wrapper](gradle/wrapper/gradle-wrapper.properties) 固定。
- 设置 `ANDROID_HOME` 指向 Android SDK，或在本目录的 `local.properties` 中设置 `sdk.dir`。使用 `adb` 时，将 SDK 的 `platform-tools` 加入 `PATH`。
- 首次构建需要下载 Gradle 和依赖。应用运行时使用本地数据，无需配置服务端。

## 构建与安装

```sh
# 确认设备已连接，安装调试版
adb devices
./gradlew installDebug

# 仅生成 APK，无需连接设备
./gradlew assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。要检查 R8 和资源压缩后的行为，可以安装单独的预览版。

```sh
./gradlew -PsideBySide assemblePreview
adb install -r app/build/outputs/apk/preview/app-preview.apk
```

| 用途 | 构建任务 | 应用 ID |
| --- | --- | --- |
| 调试和设备测试 | `assembleDebug` | `dev.wthor.wtbot.debug` |
| 独立预览 | `-PsideBySide assemblePreview` | `dev.wthor.wtbot.preview` |
| 默认预览 | `assemblePreview` | `dev.wthor.wtbot` |

预览版采用本机调试签名。不同应用 ID 的数据彼此隔离。覆盖安装需要匹配原签名，卸载会删除该应用的本地数据。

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

## 本地数据

应用在私有目录中用 `conversations.json` 保存会话，将导入的文件复制到 `attachments/`。单次最多导入 9 个文件，每个文件不超过 100 MiB。纯文本预览上限为 1 MiB。通过系统分享接收的内容单独暂存，选择接收方并确认后才会发送。

[存储层](app/src/main/java/dev/wthor/wtbot/WorkspaceStorage.kt)会按联系人合并旧会话，保留多份旧草稿及其附件和引用。[附件管理](app/src/main/java/dev/wthor/wtbot/LocalFiles.kt)只清理应用内的副本。修改序列化或文件清理逻辑时，建议先运行[迁移测试](app/src/test/java/dev/wthor/wtbot/UpgradeTest.kt)。
