# 在 Arch Linux 上连接手机

## 安装到当前用户

需要 x86_64 Arch Linux、systemd 用户会话、Node.js 26.5 或更高版本、Qt 6 Quick、Widgets、Material、SVG、Wayland、qrencode 和 xdg-open。运行 `node --version` 检查版本。压缩包内已经有 Pi Durable 和 pi-ai，用 API Key 时无需安装 Pi CLI，也无需运行 npm。

解压后进入 `WT-Bot-Linux` 目录，运行 `./install`。然后从应用菜单打开 **WT-Bot Runtime**。点「打开安卓安装包目录」，把 APK 传到自己的手机上安装。

![桌面服务和手机配对入口，使用示例数据](desktop.png)

## 首次配置

**第一步，选模型。** 点「模型设置」，在本机浏览器中添加服务，选择协议，填写 HTTPS Base URL 和 API Key。点「保存并添加模型」，读取列表或每行粘贴一个模型 ID。选中模型，核对上下文窗口和输出上限，勾选「手机可选」并保存。回到窗口刷新即可。可以继续为同一服务添加其他模型。

如果 Pi 已登录 OpenAI，可以点「模型设置 → 导入 OpenAI」，勾选后点「导入并在手机启用」。这个入口需要桌面服务能从 PATH 找到支持 `pi auth` 的 Pi CLI。登录和令牌续期由 Pi 管理。

手动填写的 API Key 以明文保存在数据目录的 `model-library.bin`，权限为 0600。私聊会把消息和必要的上下文发给所选服务，可能产生费用。推理档位、采样参数、Bot 单独设置和 Pi 导入见[模型设置](https://github.com/WThor-z/WT-Bot/blob/main/docs/models.md)。

> 如果下载的是 v0.6.2，窗口里还没有「模型设置」。请在 `~/.config/wtbot/desktop.env` 添加 `DEEPSEEK_API_KEY=自己的密钥`。已有 Pi 配置时也可以填 `WTBOT_PI_MODEL=供应商名/模型ID`，服务会读取 `~/.pi/agent/models.json`。保存文件后停止并重新启动服务。

**第二步，选一种连接方式。** 如果「手机连接」显示「仅限本机」，手机还连不上。

- **有邀请码**。点「接入中继」，粘贴以 `wtrelay1.` 开头的文本，核对地址后点「接入并重启服务」。看到「公网中继已连接」即可配对。
- **手机和电脑在同一局域网**。把下面的地址换成电脑的局域网 IP，添加到 `~/.config/wtbot/desktop.env`。文件不存在就新建，保留原有内容。执行 `chmod 600 ~/.config/wtbot/desktop.env`，在窗口中停止再启动服务。电脑最好使用固定地址。

```ini
WTBOT_LISTEN=192.168.1.20:8765
```

**第三步，扫码。** 勾选「允许这台手机管理 Bot」，点「生成配对二维码」。手机打开「设置 → 桌面 Runtime → 扫描二维码」，扫码后点「配对电脑」。再点「新建 Bot」，填 ID，选模型，保存后就可以聊天。配对码 5 分钟内有效，只能用一次。配对设备能查看全部私聊，请只给自己的手机扫码。

## 日常使用

关掉窗口后服务继续运行。从系统托盘或应用菜单可以重新打开窗口。要断开手机，点「停止服务」。安装时不会设置开机自启。

空格生成或隐藏二维码，Ctrl+R 刷新，Q 关闭窗口，? 查看快捷键。

### 更换中继

点「更换中继」后按提示操作，手机要更新远程访问或重新配对。如果手动设置了 `WTBOT_RELAY_URL`，窗口会隐藏邀请入口。移除这一行并重启即可恢复。自托管时默认使用 `~/.config/wtbot/relay/desktop.key`，可以用 `WTBOT_RELAY_KEY_FILE` 指定其他文件，自签证书另设 `WTBOT_RELAY_CERT`。

### 升级和备份

程序安装在 `~/.local/opt/wtbot`，数据默认保存在 `~/.local/share/wtbot`。设置了绝对路径 `XDG_DATA_HOME` 时优先使用其下的 `wtbot` 目录，只有旧目录存在数据库时继续使用旧目录。

升级前等回复结束，停止服务，备份整个实际数据目录和 `~/.config/wtbot`，仅允许自己访问。安装程序保留原有配置与数据。从 0.6.4 升到 0.6.5 只需更新电脑端。新版 APK 可以覆盖安装同签名的旧版。

从早于 0.6.0 的版本升级时，服务首次启动会把 `host.sqlite` 从 v1 升到 v2。旧程序读不了 v2。需要回退时，停服并另存新目录，再恢复旧程序和完整的旧备份。旧备份不含升级后收到的消息。

## 从源码构建

在仓库根目录运行 `runtime/desktop/bin/bundle`，输出在 `dist/`。需要 Android SDK、JDK、Rust、Node.js、npm、Qt 6 开发组件、qrencode、qmake6、make 和 zstd。运行 `runtime/desktop/bin/test` 可在临时目录检查模型设置和配对交互。
