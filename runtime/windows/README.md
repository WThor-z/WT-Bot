# WT-Bot 原生 Windows x64 预览版

给使用 Windows 电脑和 Android 手机的朋友发送 `WT-Bot-Windows-x64.zip`，另行私发单次中继邀请码。每台电脑单独领码。解压后直接打开 `WT-Bot.exe`，输入邀请码和自己的 DeepSeek API Key，核对服务器地址并启动。手机安装同一目录中的 APK。首次需要从手机创建 Bot 时，先勾选「允许这台手机管理 Bot」再生成配对二维码。具体步骤见[随包说明](使用说明.txt)。

当前窗口提供邀请制中继、DeepSeek、设备配对、状态和服务启停。关闭窗口会停止 Runtime，需要继续聊天时最小化。Windows 窗口不提供 Linux 的托盘、Pi 模型设置、直连配置或独立命令行管理。无需 WSL、管理员权限或预装 Node.js。当前发行包未签名。

## 进程和数据

- Rust Win32 窗口由 `windows/main.rs` 启动，后台控制线程启动同目录下的 `runtime/wtbot-runtime.exe`。窗口和服务通过继承的标准输入输出管道顺序收发本机命令，沿用四字节大端长度和 JSON 帧。没有额外的 TCP 管理端口，手机仍使用原来的授权协议。每次只在途一个请求，窗口队列和响应大小有上限。窗口关闭导致管道 EOF，服务停止接单并回收执行进程。
- 桌面窗口、注册和服务分别使用独占文件句柄。服务将禁止共享的锁句柄副本传给按需启动的 Windows Node.js 子进程。聊天数据和手机身份留在当前账户的 `%LOCALAPPDATA%\WT-Bot` 中，继承 Windows 用户目录权限。保持该目录私有，不要将其重定向到共享目录。
- 邀请码通过子进程标准输入传递。成功后保留桌面注册凭据。每次启动默认需要在本机提供模型密钥。勾选保存后使用当前 Windows 账户的 DPAPI 封装密钥，保存在 `model.dpapi`。留空会复用，取消勾选后启动会删除已保存的密钥。密钥不会写入安装包或启动参数。
- 手机配对码最多显示 5 分钟。配对设备数变化、断开中继和停止服务时隐藏。授权给手机的管理权限可以在配对后创建和修改 Bot。

## 从 Linux 构建

需要 Rust、x86_64 MinGW-w64 GCC 和 binutils、CMake、NASM、Node.js、npm、Python 3、curl、unzip 和 Android 构建环境。从 `runtime/` 运行。

```sh
rustup target add x86_64-pc-windows-gnu
cargo clippy --target x86_64-pc-windows-gnu --features windows-desktop --bins --locked -- -D warnings
desktop/bin/bundle-windows
```

构建脚本编译两个 Rust PE 程序，使用独立 npm 目录构建 Worker，并校验随包的官方 Windows x64 Node.js 26.5.0 压缩包。可用 `WTBOT_NODE_WIN_ZIP` 指定本地缓存、`WTBOT_ANDROID_APK` 指定已构建的匹配预览 APK。输出位于仓库根目录的 `dist/`，附带独立的 SHA-256 校验文件。

## 验证

在 Windows 上解压后，从 `runtime/windows/` 的 PowerShell 运行下列命令。将路径改为实际的解压目录。

```powershell
& 'C:\Apps\WT-Bot-Windows-x64\runtime\node.exe' .\smoke.mjs
```

此测试在 LocalAppData 下创建独立临时目录，使用离线模型和回环地址，验证重复启动保护、生成配对码、中文回复、空闲回收与重启读历史。无需个人密钥。实机验收还应覆盖普通用户解压启动、扫码、睡眠唤醒和关闭窗口后的进程退出。Linux 下可在独立 Wine 前缀中预检同一份程序，仍需在真实 Windows 上复核。
