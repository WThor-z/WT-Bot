# WT-Bot

在 Android 手机上聊天，用自己的电脑保存对话、调用模型。你可以给 Bot 起名字、换头像、写几句性格描述。下次打开同一个 Bot，就能接着上次的私聊往下说。

**想先看看聊天界面？** [下载 Android 9+ 安装包](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.5/WT-Bot-Android.apk)就够了。本地会话用预设回复。想让模型回答，需要再连接一台开着机的电脑。

## 下载桌面版

| WT-Bot 0.6.5 | 开始前先准备好 |
| --- | --- |
| [Windows 10/11 x64 ZIP](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.5/WT-Bot-Windows-x64.zip) | 一次性中继邀请码，以及模型服务的 API Key 或 Pi 中的 OpenAI 登录 |
| [Arch Linux x86_64 压缩包](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.5/WT-Bot-Linux-x86_64.tar.zst) | Node.js 26.5+ 和 [Qt 等依赖](runtime/desktop/README.md)。可以在同一个局域网里直连 |

两个包里都有 Android 安装包、Pi Durable 和 pi-ai。Windows 还带了 Node.js。**用 API Key 聊天无需另装 Pi。** 只有复用 Pi 的 OpenAI 登录时才需要本机的 Pi CLI。 [发布说明与校验文件](https://github.com/WThor-z/WT-Bot/releases/tag/v0.6.5)

**0.6.5 新增[从 Pi 导入 OpenAI 聊天模型](docs/models.md#从-pi-导入-openai-聊天模型)。** 打开电脑上的「模型设置 → 导入 OpenAI」，勾选要用的模型并保存。手机在「桌面 Runtime」点「重新连接」刷新列表，已有 Bot 仍用原来的模型。

从 0.6.4 升级只需更新电脑端。等回复结束，停止服务并备份数据，再安装新版。仍在用 0.6.3 或更早版本的手机建议覆盖安装新版 APK，其中包含断线重连修复。

## 用 Windows 连上第一台手机

1. **在电脑上解压 ZIP。** 右键选「全部解压」，保留整个 `runtime` 文件夹，双击 `WT-Bot.exe`。将旁边的 `WT-Bot-Android.apk` 装到手机上。
2. **配置模型。** 点「模型设置」，在浏览器中添加服务和模型，或直接导入 Pi 已登录的 OpenAI 模型。核对规格，勾选「手机可选」并保存。只用官方 DeepSeek 时也可以直接在主窗口填写 API Key。
3. **连接中继。** 向邀请你的朋友或管理员领取以 `wtrelay1.` 开头的码，每台电脑用一个。粘贴邀请码，点「连接并启动」，核对地址后确认。
4. **给自己的手机授权。** 看到「中继已连接」后，先勾选「允许这台手机管理 Bot」，再点「生成配对二维码」。扫码的设备能看到电脑上所有 Bot 的私聊，请勿转发。
5. **在手机上扫码。** 打开「WT-Bot」，从侧栏进入「设置 → 桌面 Runtime → 扫描二维码」，扫完点「配对电脑」。二维码 5 分钟内有效。
6. **新建 Bot。** 填写 Bot ID，例如 `momo`，选择模型并保存。点开它，试着问一句「给我推荐一道十分钟能做好的晚饭」。

聊天时，电脑会把消息和必要的上下文发给你选的模型服务，费用由你的模型账户承担。Windows 窗口可以最小化，关闭就会停止服务。下次启动时邀请码留空，已保存的密钥也可以留空。

如果手机上没有「新建 Bot」，请核对第 4 步的权限，重新生成二维码配对。[更多常见问题](runtime/windows/README.md)

## 继续了解

- [Linux 安装与直连](runtime/desktop/README.md) · [模型设置](docs/models.md) · [自己部署中继](docs/runtime/relay.md#自托管基础中继)
- [开发指南](docs/README.md) · [产品路线图](docs/roadmap.md) · [贡献指南](AGENTS.md)
