# WT-Bot Runtime 桌面窗口

![桌面服务状态与手机配对入口，示例数据](desktop.png)

在 Linux 桌面点击 **WT-Bot Runtime** 即可启动 Rust 服务并查看连接状态。打开安卓安装包目录，将 APK 安装到自己的手机上。点击「生成配对二维码」，手机进入「设置 → 桌面 Runtime → 扫描二维码」。配对码 5 分钟内有效，仅可使用一次。配对后能查看所有桌面 Bot 的私聊，勾选管理权限后还能新建和修改 Bot。只给自己的设备扫码。

关掉窗口后 Rust 服务继续运行。在右上角系统托盘展开应用图标，点击绿色的 **WT-Bot** 气泡即可重新打开窗口，右键菜单也能打开安卓安装包目录。点击窗口中的「停止服务」并确认后，手机会断开，托盘图标也随之退出。此时可以从应用菜单再次启动。安装程序不启用开机自启。

托盘由独立的用户服务 `wtbot-tray.service` 提供，它通过 Qt 的系统托盘接口注册应用图标。窗口关闭时会释放 Qt Quick 界面和配对码，托盘无需轮询聊天状态。没有图形会话或系统托盘时仍可用命令行和应用菜单。

## 安装到当前用户

发行包面向 x86_64 Arch Linux，使用 systemd 用户会话、Qt 6 Quick、Widgets、Material、SVG、Wayland、qrencode 及 Node.js 26.5 或更高版本。解压后在发行包内运行 `./install`。脚本把程序装到 `~/.local/opt/wtbot`，启动器装到 `~/.local/share/applications/wtbot-desktop.desktop`。业务数据默认在 `~/.local/share/wtbot`。配置了绝对路径 `XDG_DATA_HOME` 时优先使用其下的 `wtbot` 目录，只有旧目录存在数据库时沿用旧目录。详见[目录选择](../README.md)。升级前先停止服务。安装程序保留原有配置与数据。

配套 Android 0.6.0 的 Runtime 首次启动时会将 `host.sqlite` 从 v1 升到 v2，用于保存 Bot 头像。升级前等任务结束，停止服务，把整个实际数据目录备份到仅自己可读的独立目录。保留原数据目录、主机地址和配对配置。已有的「WT-Bot 预览」可以直接覆盖安装同签名 APK，无需卸载或重新配对。

旧程序无法直接打开 v2。确需回退时先停服，另存升级后的目录，配套恢复旧程序和升级前的完整备份。升级后收到的新消息不在旧备份中。

## 首次配置

**收到中继邀请码**时，在「手机连接」旁点「接入中继」，粘贴管理员提供的 `wtrelay1.` 文本，核对地址后点「接入并重启服务」。等公网中继连接成功，再为自己的手机生成配对二维码。中继邀请码与手机配对码不能互换。已有注册可点「更换中继」，切换后手机要更新远程访问或重新配对。注册失败可在有效期内用原码重试。中继不提供模型凭据。

已有配置的电脑无需重复设置。新电脑默认只接受本机命令。要配对手机，在私有文件 `~/.config/wtbot/desktop.env` 中配置已部署的 WSS 中继或手机可达的固定局域网地址，保存后在窗口中停止并重新启动服务。下列值为示例。

```ini
WTBOT_RELAY_URL=wss://relay.example.org/ws
WTBOT_PI_MODEL=provider/model-id
# 也可只使用局域网地址
# WTBOT_LISTEN=192.168.1.20:8765
```

手动配置 `WTBOT_RELAY_URL` 时优先使用指定的服务器，隐藏邀请入口。需要改用邀请码时，先删除该手动配置并重启服务。默认中继注册密钥位于 `~/.config/wtbot/relay/desktop.key`，也可设置 `WTBOT_RELAY_KEY_FILE`。自签证书另设 `WTBOT_RELAY_CERT`。Pi 读取本机 `~/.pi/agent/models.json`。安装包不含个人配置、配对码、密钥和聊天。新配对时可以授予管理权限，直接在手机创建第一个 Bot。发送消息会使用配置的模型服务，可能产生费用。

| 快捷键 | 操作 |
| --- | --- |
| 空格 | 生成或隐藏配对二维码 |
| Ctrl+R | 刷新状态 |
| Q | 关闭窗口 |
| ? | 快捷键帮助 |

## 从源码构建

从仓库根目录运行 `runtime/desktop/bin/bundle`，需要已配置的 Android SDK、JDK、Rust、Node.js、npm、Qt 6 开发组件、qrencode、qmake6、make 和 zstd。输出到 `dist/`。运行 `runtime/desktop/bin/test` 可在临时目录中检查配对交互，不访问真实会话。窗口只访问 Rust 控制套接字和用户级 systemd 服务，模型调用仍由按需启动的 TypeScript worker 负责。
