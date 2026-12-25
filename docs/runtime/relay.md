# 用邀请码接入中继或自行部署

[开发文档](../README.md) · [直连配对与私聊](mobile.md) · [中继协议](remote-protocol.md) · [网络配置](remote-access.md)

拿到了 `wtrelay1.` 开头的码，按[接入步骤](#收到中继邀请码)在电脑上登记。只有一台自己的 Linux 服务器，可以[自托管基础中继](#自托管基础中继)，给每台电脑分配独立密钥。基础中继不签发邀请码。

手机和家里的电脑都主动连接中继，家里无需公网 IP 或端口转发。如果两台设备已经能通过局域网、Tailscale 或 WireGuard 互访，Linux 桌面也可以[直接连接](mobile.md#连接个人电脑)。

**每个人只给自己的手机扫码。** 多台电脑可以连接同一个 WSS 地址，各有独立注册凭据。共用中继不会共享 Bot 或私聊，也不会建立多人话题。中继转发加密流量，电脑保存完整会话并调用模型。电脑离线时，手机仍能看近期历史、保留草稿和排队。

## 收到中继邀请码

从 0.6.2 开始，使用支持邀请注册的服务时，朋友只需要收到一段以 `wtrelay1.` 开头的文本。不需要服务器登录权限、手动配置证书或复制长期密钥。请通过可信渠道收取邀请码，核对完整地址，避免把邀请码转发给别人或写进日志。

1. Windows x64 用户请按[Windows 版说明](../../runtime/windows/README.md)在窗口输入邀请码并[配置模型](../models.md)，点击「连接并启动」，确认中继地址。Linux 用户打开桌面窗口，点击「接入中继」。粘贴邀请码，核对服务地址，点击「接入并重启服务」。有任务执行时先等它结束。
2. 看到「公网中继已连接」后，点击「生成配对二维码」。手机通过原来的[配对流程](mobile.md)连接个人电脑。手机配对码以 `wtbot2.` 或 `wtbot1.` 开头，用途不同。
3. 如果收到新的邀请码，Windows 用户先停止服务再填写新码，Linux 用户点「更换中继」切换。成功后在直连网络更新远程访问，只有中继路径的手机需要重新配对。更换服务不会撤销旧服务端的授权，请联系原管理员撤销。

命令行可运行 `wtbot-runtime relay-enroll`，从标准输入读一行邀请码，成功后重启桌面服务。建议用隐藏输入的方式，避免邀请码出现在终端历史或命令行参数里。

```bash
read -rs -p '中继邀请码 ' invite
printf '\n'
printf '%s\n' "$invite" | wtbot-runtime relay-enroll
unset invite
```

切换时显式加 `--replace`。注册命令与 `serve` 要使用相同数据目录。凭据保存在私有的 `relay.json`，临时文件 `relay.pending` 用于在回执丢失时重试同一个码。旧配置在成功前保留。显式传入的 `serve --relay` 或安装版设置的 `WTBOT_RELAY_URL` 优先，手动配置的桌面会隐藏邀请码入口。要改用邀请，请先移除手动中继配置并重启桌面服务。保留原配置备份。

## 自托管基础中继

本仓库的基础中继读取本机密钥文件，不签发或兑换邀请码。可独立部署，无需注册外部服务。邀请注册服务及其管理数据单独维护，客户端没有预设公共地址。

### 在服务器上启动中继

从源码构建独立中继包，在仓库根目录运行 `runtime/deploy/bundle-relay`。解压 `dist/` 下的中继压缩包，里面有 `wtbot-runtime`、反向代理模式的 systemd 示例和这份说明。用 `./wtbot-runtime --version` 检查目标机是否能运行。如系统架构或 glibc 版本不兼容，可在目标系统构建。

下文假设两台 Linux 机器均能运行[发布构建](../../runtime/README.md#构建和启动)的 `wtbot-runtime`，并已把程序放进 PATH。中继只需要这个可执行文件，桌面仍需 Node.js 与编译后的 worker。将 `relay.example.org` 换成手机与电脑都能访问的真实域名或 IP。示例采用独立端口 8443 和固定的自签证书。

```sh
umask 077
relay_dir="$HOME/.local/share/wtbot-relay"
wtbot-runtime relay-init --dir "$relay_dir" --host relay.example.org
wtbot-runtime relay --dir "$relay_dir" --bind 0.0.0.0:8443
```

只在中继服务器放行选定的 TCP 端口。初始化要求空目录，重启只运行最后一条命令。中继账户应独占目录（0700）和私钥（0600）。可将中继、桌面各自交给系统服务管理器运行，配置失败重启并沿用同一目录。

| 文件 | 用途 | 放在哪里 |
| --- | --- | --- |
| `tls.key` | 中继的 TLS 私钥 | 只保存在服务器 |
| `relay.der` | 中继的公开证书，主机名必须和连接地址一致 | 服务器和电脑 |
| `desktop.key` | 首台电脑的注册密钥，登记名 `default` | 服务器和首台电脑，按私钥保护 |
| `desktops/<name>.key` | 后续电脑各自的注册密钥 | 服务器和指定电脑，按私钥保护 |

升级已有的基础中继时，保留目录、地址和证书。原来的 `desktop.key` 和 0.6.1 的 `desktops/<name>.key` 仍然有效。每轮间隔一秒刷新密钥，移除某个文件只停用对应路由，备份请放在登记目录之外。不要把同一份密钥分给多台电脑。0.6.2 的桌面程序不再提供管理其他用户的命令。

## 在电脑上启用远程访问

下例供拥有中继服务器管理权限的首台电脑使用。通过已经核对主机身份的 SSH 连接复制默认注册密钥和公开证书。示例中的 `relay-user` 替换为中继账户。不要复制服务器私钥、桌面数据库或模型密钥到对端。

```sh
umask 077
client_dir="$HOME/.config/wtbot/relay"
install -d -m 700 "$client_dir"
scp relay-user@relay.example.org:.local/share/wtbot-relay/desktop.key "$client_dir/"
scp relay-user@relay.example.org:.local/share/wtbot-relay/relay.der "$client_dir/"
chmod 600 "$client_dir/desktop.key"
wtbot-runtime serve --relay wss://relay.example.org:8443/ \
  --relay-key-file "$client_dir/desktop.key" --relay-cert "$client_dir/relay.der"
```

如果原来已有服务，先正常停掉旧进程，沿用它的用户、数据目录、worker 路径和模型环境。上述命令只发起出站连接。要在家优先走局域网，在同一条 `serve` 命令上再加 `--listen 192.168.1.20:8765`，换成电脑实际的局域网地址。手机直连端口不要映射到公网。

另开一个本机终端，用相同的数据目录检查状态。

```sh
wtbot-runtime status
wtbot-runtime pair --relay --qr
```

确认 `relay.state` 为 `online` 后，在 Android「设置 → 桌面 Runtime」扫码，核对中继地址和电脑指纹后配对。若使用自定义 `--data-dir`，每条桌面命令都要传入相同路径。未配置模型也可以验证配对和查历史。创建 Bot 与模型设置见[桌面使用指南](../../runtime/README.md)。

| 需要的路径 | 配对命令 |
| --- | --- |
| 仅通过中继 | `wtbot-runtime pair --relay --qr` |
| 先试局域网，不通再走中继 | `wtbot-runtime pair --host 192.168.1.20 --relay --qr` |
| 仅通过直连 | `wtbot-runtime pair --host 192.168.1.20 --qr` |

每个码只能使用一次，有效期 5 分钟，重新生成会使前一个失效。二维码宽度随地址与字段变化。回环测试中仅中继的样本宽 93 列，双路样本宽 97 列。如果终端折行，请加宽窗口或去掉 `--qr`，经可信渠道复制文本码。普通配对允许读写全部 Bot 的私聊，只有明确加上 `--manage-bots` 才会授予[管理权限](bots.md)。请勿把二维码、文本码、令牌或密钥放入日志和工单。

## 已经配对的手机

原先用直连的手机无需解除配对。桌面同时开启直连和中继后，在能直连的网络里点连接卡片右侧的重新连接图标，再选「启用远程访问」。确认中继地址后，手机通过原有的直连申请中继凭据，保留设备 ID、聊天历史和待确认的请求。已有双路连接的手机可展开「连接详情与高级设置」，选择「更新远程访问」会撤销旧的中继凭据。仅通过中继配对的手机没有直连地址，无法用此入口换路。

双路设备在直连 TCP 建立失败后转用中继，45 秒内的新请求优先使用中继。点「重新连接」会立即重新尝试直连。桌面证书异常、设备撤权或请求已发出却没收到回执时，传输层不会换一条线路盲目重发。同步器按[原请求和持久游标](mobile.md)核对。

## 已有 HTTPS 反向代理

若已有公网可信证书，可在同一台服务器上使用 `wtbot-runtime relay --dir "$relay_dir" --bind 127.0.0.1:9080 --behind-proxy`，由本机代理接收外部 WSS 并把该路径的 WebSocket Upgrade 转发到回环端口。代理须允许双向二进制消息和长期连接，空闲超时应长于心跳检测窗口。此模式下各台电脑仍需独立注册密钥。电脑改用代理的完整 `wss://` 地址并省略 `--relay-cert`。证书必须同时受 Android 与 Rust 客户端信任。地址不接受用户名、密码、查询参数或片段。外层 TLS 终止处能看到路由凭据，请使用自己信任的代理并禁用帧内容日志。不要把桌面管理 socket 或 `--listen` 端口接到此代理。

### 用现有 Caddy 站点部署

可以让多个应用共用已有域名和证书。下面的配置只把 WT-Bot 专用路径交给独立的回环端口。保留站点中已有的兜底 `handle` 和其他路径。修改前先备份原配置并记录原服务健康状态。

```caddyfile
handle /wtbot/v1/link {
    reverse_proxy 127.0.0.1:18961 {
        stream_close_delay 30s
    }
}
```

桌面使用 `wss://relay.example.org/wtbot/v1/link`，省略 `--relay-cert`。参见 [Caddy 的路径匹配](https://caddyserver.com/docs/caddyfile/directives/handle)和 [WebSocket 连接在重载时的行为](https://caddyserver.com/docs/caddyfile/directives/reverse_proxy#streaming)。重载可能关闭旧配置的 WebSocket，新增块的延时设置只作用于使用该块的连接。重载后复查已有服务和 WT-Bot。

[systemd 单元](../../runtime/deploy/wtbot-relay.service)使用独立的无登录账户 `wtbot-relay`，可执行文件位于 `/opt/wtbot-relay/wtbot-runtime`。初始化目录为 `/var/lib/wtbot-relay`，属主为该账户，权限 0700。首次在服务器上准备账户、安装发布程序后，用该账户运行一次 `relay-init`。保留已生成的密钥，后续升级不要重新初始化。安装单元后执行以下检查。

```sh
sudo systemd-analyze verify /etc/systemd/system/wtbot-relay.service
sudo systemctl daemon-reload
sudo systemctl enable --now wtbot-relay.service
sudo ss -ltn 'sport = :18961'
sudo -u caddy caddy validate --adapter caddyfile --config /etc/caddy/Caddyfile
sudo systemctl reload caddy
```

只应看到 `127.0.0.1:18961`。由管理员向每台桌面分别交付对应注册密钥，保持权限 0600。反向代理部署时只需要这份注册密钥，不分发中继 TLS 私钥。代理日志会记录来源地址和时间。限制日志读权限和保留期限，避免记录 WebSocket 帧。迁移时先验证新路径再配对。回滚时恢复并校验原代理配置、重载代理，然后停用专用单元。

## 排障与撤权

| 现象 | 检查和处理 |
| --- | --- |
| `connecting` 或 `unavailable` | 检查电脑到中继的 DNS、端口、系统时间、证书和代理 Upgrade 配置。桌面自动退避重连，局域网直连仍可用 |
| `denied` | 核对服务器登记文件是否有效，桌面是否使用了分给它的密钥，管理员是否已撤销该登记 |
| 手机上提示联系不到电脑 | 确认电脑未睡眠、服务在运行且 `relay.state` 为 `online`。中继不缓存手机请求 |
| 中继凭据失效或地址变更 | 双路设备回到原网络后直连并更新远程访问。只有中继的设备需核实旧请求结果，再重新配对 |
| 桌面或中继证书验证失败 | 停止尝试并核对目标、系统时间和证书。换中继自签证书时要同步更新电脑上的 `relay.der` 和手机上的路由。保留电脑的 `mobile.sqlite` 以维持桌面身份 |
| 手机丢失 | 在电脑执行 `wtbot-runtime devices`，核对 ID 后运行 `wtbot-runtime revoke <设备ID>`。直连与中继授权一起撤销。手机已缓存的记录不会被远程删除 |

若手机丢失，请在自己的电脑撤销手机授权。若注册凭据泄露，使用邀请的用户联系管理员停用对应路由；自行部署时在服务器移除相应密钥文件并更新配置。中继撤权不影响已配对手机的局域网直连。路由改变后需更新手机。

2026-12-25 用[双桌面回归脚本](../../runtime/worker/test/shared-relay.ts)在 Linux 本机启动一个 WSS 中继、两套独立 Runtime 和两个模拟手机客户端。相同 Bot ID 与请求号对应不同输入，两边收到各自的离线回复。中继重启后仍只读到各自的历史。撤销其中一台后它无法再次接入，另一台仍可查历史。另用旧版个人中继和旧桌面完成配对，只升级中继后，原客户端无需重新配对即可查询历史。回环代理端口另以 64 条模拟路由、192 条 WebSocket 连接检查转发内容，未包含外部代理或 TLS 的开销。这些测试不代表公网容量。

回环联调方法见[专用模拟器测试](mobile.md#专用模拟器联调)。已完成一次[蜂窝网络实测](mobile.md#真机蜂窝网络与公网中继)。不同运营商、实际切网、电脑睡眠恢复和续航仍需单独验证。
