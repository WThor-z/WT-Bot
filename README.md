# WT-Bot

在自己的电脑上运行 Bot，用 Android 手机随时和它聊天。每个 Bot 都有独立的私聊和历史记录。电脑负责保存记录和调用模型，聊天时要保持开机、联网。

## 下载 v0.6.2 预览版

[**Windows 10/11 x64（含安卓安装包）**](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.2/WT-Bot-Windows-x64.zip) · [Android 9+ APK](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.2/WT-Bot-Android.apk) · [Arch Linux x86_64](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.2/WT-Bot-Linux-x86_64.tar.zst) · [发布说明与校验文件](https://github.com/WThor-z/WT-Bot/releases/tag/v0.6.2)

**Windows 版需要中继邀请码。** 请向邀请你的朋友或中继管理员私下领取以 `wtrelay1.` 开头的一次性邀请码，每台电脑一个。还没有邀请码？可以只装 APK，先用预设回复体验离线聊天。

## Windows 电脑 + Android 手机

1. **在电脑上解压。** 右键下载的 ZIP，选「全部解压」，保留 `runtime` 文件夹，双击 `WT-Bot.exe`。无需安装其他软件。
2. **连接中继。** 粘贴邀请码和[自己的 DeepSeek API Key](https://platform.deepseek.com/api_keys)，点「连接并启动」，核对中继地址后确认。消息和必要的上下文会发给 DeepSeek，费用由你的模型账户承担。
3. **生成二维码。** 看到「中继已连接」后，勾选「允许这台手机管理 Bot」，再点「生成配对二维码」。二维码 5 分钟内有效，只给自己的手机扫。
4. **在手机上配对。** 安装上方的 APK 或解压目录里的 `WT-Bot-Android.apk`。打开「WT-Bot 预览」，从侧栏进入「设置 → 桌面 Runtime → 扫描二维码」，扫电脑上的码，点「配对电脑」。
5. **开始聊天。** 在手机上点「新建 Bot」，填写 Bot ID（例如 `momo`），选择模型并保存。点列表里的 Bot，发出第一条消息。

**下次使用**时打开 `WT-Bot.exe`，邀请码留空。已保存密钥的用户可直接点「连接并启动」，否则重新输入 API Key。窗口可以最小化，关闭会停止服务。

**找不到「新建 Bot」？** 在电脑上勾选管理权限，重新生成二维码并配对。

## 其他平台与开发

Arch Linux 用户请按[桌面安装与模型配置指南](runtime/desktop/README.md#安装到当前用户)启动服务，可选择[局域网直连](docs/runtime/mobile.md#连接个人电脑)或[接入中继](docs/runtime/relay.md#收到中继邀请码)。

[Windows 版说明](runtime/windows/README.md) · [自建中继](docs/runtime/relay.md#自托管基础中继) · [产品路线图](docs/roadmap.md) · [开发文档](docs/README.md)
