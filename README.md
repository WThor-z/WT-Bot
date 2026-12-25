# WT-Bot

在 Android 手机上聊天，用自己的电脑保存对话、调用模型。你可以给 Bot 起名字、换头像、写几句性格描述。下次打开同一个 Bot，就能接着上次的私聊往下说。

**想先看看聊天界面？** [下载 Android 9+ 安装包](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.4/WT-Bot-Android.apk)就够了。本地会话用预设回复。想让模型回答，需要再连接一台开着机的电脑。

## 下载桌面版

| WT-Bot 0.6.4 | 开始前先准备好 |
| --- | --- |
| [Windows 10/11 x64 ZIP](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.4/WT-Bot-Windows-x64.zip) | 一次性中继邀请码和模型服务的 API Key |
| [Arch Linux x86_64 压缩包](https://github.com/WThor-z/WT-Bot/releases/download/v0.6.4/WT-Bot-Linux-x86_64.tar.zst) | Node.js 26.5+ 和 [Qt 等依赖](runtime/desktop/README.md)。可以在同一个局域网里直连 |

两个包里都有 Android 安装包、Pi Durable 和 pi-ai。Windows 还带了 Node.js。**不用单独安装 Pi，也不用注册 Pi 账号。** [发布说明与校验文件](https://github.com/WThor-z/WT-Bot/releases/tag/v0.6.4)

**已经在用 0.6.3？只需覆盖安装新版 Android 应用。** 0.6.4 修复了手机闲置断线后，回到聊天仍要手动重连的问题。原有配对可以继续用，电脑端无需升级。

从 0.6.2 升级时，手机也可以直接覆盖安装，应用名称改为「WT-Bot」。要使用[模型设置](docs/models.md)，请先停止电脑端服务，备份数据后再升级电脑端。

## 用 Windows 连上第一台手机

1. **在电脑上解压 ZIP。** 右键选「全部解压」，保留整个 `runtime` 文件夹，双击 `WT-Bot.exe`。将旁边的 `WT-Bot-Android.apk` 装到手机上。
2. **配置模型。** 点「模型设置」，在浏览器中添加服务和模型。核对规格，勾选「手机可选」并保存。只用官方 DeepSeek 时也可以直接在主窗口填写 API Key。
3. **连接中继。** 向邀请你的朋友或管理员领取以 `wtrelay1.` 开头的码，每台电脑用一个。粘贴邀请码，点「连接并启动」，核对地址后确认。
4. **给自己的手机授权。** 看到「中继已连接」后，先勾选「允许这台手机管理 Bot」，再点「生成配对二维码」。扫码的设备能看到电脑上所有 Bot 的私聊，请勿转发。
5. **在手机上扫码。** 打开「WT-Bot」，从侧栏进入「设置 → 桌面 Runtime → 扫描二维码」，扫完点「配对电脑」。二维码 5 分钟内有效。
6. **新建 Bot。** 填写 Bot ID，例如 `momo`，选择模型并保存。点开它，试着问一句「给我推荐一道十分钟能做好的晚饭」。

聊天时，电脑会把消息和必要的上下文发给你选的模型服务，费用由你的模型账户承担。Windows 窗口可以最小化，关闭就会停止服务。下次启动时邀请码留空，已保存的密钥也可以留空。

如果手机上没有「新建 Bot」，请核对第 4 步的权限，重新生成二维码配对。[更多常见问题](runtime/windows/README.md)

## 继续了解

- [Linux 安装与直连](runtime/desktop/README.md) · [模型设置](docs/models.md) · [自己部署中继](docs/runtime/relay.md#自托管基础中继)
- [开发指南](docs/README.md) · [产品路线图](docs/roadmap.md) · [贡献指南](AGENTS.md)
