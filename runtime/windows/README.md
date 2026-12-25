# 在 Windows 上使用 WT-Bot

[下载与首次配对](../../README.md) · [更换模型](../../docs/models.md) · [随包说明](使用说明.txt)

解压后双击 `WT-Bot.exe`。程序自带 Node.js 和 Pi 依赖，无需管理员权限、WSL 或 npm。聊天时请保持窗口打开，可以最小化。下次启动时，邀请码留空。

首次启动需要中继邀请码。从 0.6.3 开始，可以在启动服务前点「模型设置」。浏览器会打开本机设置页。添加服务后，批量选择模型，核对规格，勾选「手机可选」并保存。回到主窗口，API Key 可以留空。想针对不同 Bot 调整温度和输出上限，见[模型设置](../../docs/models.md)。

如果已在 Pi 登录 OpenAI，点「模型设置 → 导入 OpenAI」，勾选模型后点「导入并在手机启用」。这个入口需要 PATH 中有支持 `pi auth` 的 `pi.exe`。使用 API Key 时无需安装 Pi CLI。

## 常见问题

**邀请码从哪里来？** 向邀请你的朋友或中继管理员领取。每台电脑一个，以 `wtrelay1.` 开头。仓库提供的基础中继不签发邀请码。Windows 窗口暂时不支持局域网直连。

**电脑连上了，手机没法新建 Bot？** 先勾选「允许这台手机管理 Bot」，再生成二维码，重新配对。配对会开放电脑上的全部私聊，请只给自己的设备扫码。

**换了密钥怎么更新？** 如果用「模型设置」添加，在左侧选服务，填新密钥并保存。这个密钥始终由当前账户的 DPAPI 加密保存。

如果用主窗口的快捷设置，等当前回复结束，点「停止服务」，输入新密钥，再点「连接并启动」。勾选保存后，程序会用当前 Windows 账户的 DPAPI 加密。取消勾选并启动一次可清掉旧密钥。

**解压到新目录，记录还在吗？** 在同一个 Windows 账户下，聊天和设备身份保存在 `%LOCALAPPDATA%\WT-Bot`。升级前先退出程序，备份整个数据目录。不要把这个目录发给其他人。

## 开发与打包

窗口通过标准输入输出管道管理同包的 Rust 服务。[窗口](ui.rs)负责表单和二维码，[控制线程](controller.rs)负责注册、密钥和服务启停。关闭窗口时管道断开，服务停止接收消息并回收 Node 进程。程序未签名。

## 从 Linux 构建

需要 Rust、x86_64 MinGW-w64 GCC 和 binutils、CMake、NASM、Node.js、npm、Python 3、curl、unzip 和 Android 构建环境。从 `runtime/` 运行。

```sh
rustup target add x86_64-pc-windows-gnu
cargo clippy --target x86_64-pc-windows-gnu --features windows-desktop --bins --locked -- -D warnings
desktop/bin/bundle-windows
```

构建脚本编译两个 Rust PE 程序，使用独立 npm 目录构建 Worker，并校验随包的官方 Windows x64 Node.js 26.5.0 压缩包。可用 `WTBOT_NODE_WIN_ZIP` 指定本地缓存、`WTBOT_ANDROID_APK` 指定已构建的同版本 APK。输出位于仓库根目录的 `dist/`，附带独立的 SHA-256 校验文件。

## 验证

在 Windows 上解压后，从 `runtime/windows/` 的 PowerShell 运行下列命令。将路径改为实际的解压目录。

```powershell
& 'C:\Apps\WT-Bot-Windows-x64\runtime\node.exe' .\smoke.mjs
```

此测试在 LocalAppData 下创建独立临时目录，使用离线模型和回环地址，验证模型库加密读写、重复启动保护、生成配对码、中文回复、空闲回收与重启读历史。无需个人密钥。实机验收还应覆盖普通用户解压启动、扫码、睡眠唤醒和关闭窗口后的进程退出。Linux 下可在独立 Wine 前缀中预检同一份程序，仍需在真实 Windows 上复核。
