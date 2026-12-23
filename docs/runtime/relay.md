# 从外网连接个人电脑

[开发文档](../README.md) · [直连配对与私聊](mobile.md) · [中继协议](remote-protocol.md) · [网络配置](remote-access.md)

如果手机和电脑已经能通过局域网、Tailscale 或 WireGuard 互访，可以直接[用 TLS 连接](mobile.md#连接个人电脑)。如果希望手机在外面也能用，又不想一直开 VPN，可以在一台双方都能访问的 Linux 服务器上运行 WT-Bot 中继。家里的电脑和手机都主动连向这台服务器。电脑无需公网 IP，也不用在家用路由器上转发端口。

一个中继实例服务一台桌面电脑及其已授权的手机。仓库提供自托管程序，没有预设公共节点。中继转发加密流量，电脑保存完整会话并调用模型。电脑离线时，手机仍能看本机近期历史、保留草稿和排队，恢复连接后再同步。

## 在服务器上启动中继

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
| `desktop.key` | 允许电脑向该中继注册 | 服务器和电脑，按私钥保护 |

## 在电脑上启用远程访问

通过已经核对主机身份的 SSH 连接复制后两个文件。示例中的 `relay-user` 替换为中继账户。不要复制服务器私钥、桌面数据库或模型密钥到对端。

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

若已有公网可信证书，可在同一台服务器上使用 `wtbot-runtime relay --dir "$relay_dir" --bind 127.0.0.1:9080 --behind-proxy`，由本机代理接收外部 WSS 并把该路径的 WebSocket Upgrade 转发到回环端口。代理须允许双向二进制消息和长期连接，空闲超时应长于心跳检测窗口。此模式下中继仍需 `desktop.key`。电脑改用代理的完整 `wss://` 地址并省略 `--relay-cert`。证书必须同时受 Android 与 Rust 客户端信任。地址不接受用户名、密码、查询参数或片段。外层 TLS 终止处能看到路由凭据，请使用自己信任的代理并禁用帧内容日志。不要把桌面管理 socket 或 `--listen` 端口接到此代理。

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

只应看到 `127.0.0.1:18961`。在桌面通过可信 SSH 通道取得 `desktop.key`，保持权限 0600。反向代理部署时只需要这份注册密钥，不分发中继 TLS 私钥。代理日志会记录来源地址和时间。限制日志读权限和保留期限，避免记录 WebSocket 帧。迁移时先验证新路径再配对。回滚时恢复并校验原代理配置、重载代理，然后停用专用单元。

## 排障与撤权

| 现象 | 检查和处理 |
| --- | --- |
| `connecting` 或 `unavailable` | 检查电脑到中继的 DNS、端口、系统时间、证书和代理 Upgrade 配置。桌面自动退避重连，局域网直连仍可用 |
| `denied` | 核对服务器和桌面使用的 `desktop.key` 是否匹配。一台中继只应配置一台桌面 |
| 手机上提示联系不到电脑 | 确认电脑未睡眠、服务在运行且 `relay.state` 为 `online`。中继不缓存手机请求 |
| 中继凭据失效或地址变更 | 双路设备回到原网络后直连并更新远程访问。只有中继的设备需核实旧请求结果，再重新配对 |
| 桌面或中继证书验证失败 | 停止尝试并核对目标、系统时间和证书。换中继自签证书时要同步更新电脑上的 `relay.der` 和手机上的路由。保留电脑的 `mobile.sqlite` 以维持桌面身份 |
| 手机丢失 | 在电脑执行 `wtbot-runtime devices`，核对 ID 后运行 `wtbot-runtime revoke <设备ID>`。直连与中继授权一起撤销。手机已缓存的记录不会被远程删除 |

若 `desktop.key` 泄露，先停中继，在全新私有目录初始化并替换两端配置。路由和自签证书都会改变，需同步更新手机。电脑的设备令牌独立于中继密钥。系统没有为公网多租户提供账号隔离、流量计费或抗拒绝服务保障。

回环联调方法见[专用模拟器测试](mobile.md#专用模拟器联调)。已完成一次[蜂窝网络实测](mobile.md#真机蜂窝网络与公网中继)。不同运营商、实际切网、电脑睡眠恢复和续航仍需单独验证。
