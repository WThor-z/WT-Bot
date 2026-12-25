# WT-Bot 远程连接与网络配置

[自托管中继](relay.md) · [中继协议](remote-protocol.md) · [设备配对](mobile.md) · [桌面服务构建](../../runtime/README.md#构建和启动) · [长期资源测量](../runtime-resources.md#配对连接的长时间测试)

电脑需要保持开机并运行桌面服务。[Windows 窗口](../../runtime/windows/README.md)目前需要中继邀请码。Linux 可以根据手机平时在哪里使用来选连接方式。只在家用，选局域网。出门时已有私网，沿用现有配置。想把手机 VPN 留给其他应用，可以选中继。

- [局域网直连](mobile.md#连接个人电脑)和[个人 Tailscale 配置](#个人-tailscale-配置)只需要电脑监听一个可达的私网地址，适合已有网络或不准备维护服务器的用户。
- [应用内中继](relay.md)需要一台能同时被手机和电脑访问的服务器。两端主动建立 WSS 连接，电脑无需开放手机入站端口。

截至 2026-12-20，两种传输均已完成本机回环与专用模拟器联调。另在一台 Android 真机上经蜂窝网络和公网 Caddy 代理完成[中继中断与恢复测试](mobile.md#真机蜂窝网络与公网中继)。0.6.1 支持自行部署共享中继，项目没有预设托管节点、自动发现或公网打洞。不同运营商、移动网络切换和手机续航仍需验证。

## 现有协议需要什么

手机与电脑之间需要一条有序双向字节流。

- [Rust 入口](../../runtime/src/main.rs)默认只开本机管理用的 Unix socket。`serve --listen` 额外绑定一个 IP 和端口，配对时 `--host` 与实际监听端口一起写入邀请。`serve --relay` 单独配置出站 WSS 地址及注册密钥，可与监听并用。
- [Android 传输层](../../android/app/src/main/java/dev/wthor/wtbot/RemoteWire.kt)在 TCP 或[中继通道](../../android/app/src/main/java/dev/wthor/wtbot/RelayWire.kt)内协商 TLS 1.2 或 1.3，在提交配对密钥或设备令牌前验证桌面自签证书的 DER SHA-256 指纹、有效期和签名。主机名或 IP 用于寻址，证书指纹用于识别电脑。
- 握手后双方交换 **4 字节大端长度 + UTF-8 JSON**。每条连接只有一个请求，`watch` 可返回多帧。直连使用原始 TLS，不能加 HTTP 或 PROXY 头。使用中继时，代理可终止外层 WSS，必须保留转发通道内的桌面 TLS。客户端不处理网页登录跳转。

## 已实现的选择与后续验证

每台电脑共享一条出站控制连接。手机验证固定的桌面指纹，经确认的直连和中继端点使用同一设备身份。只有直连 TCP 建连失败才自动改走中继，证书错误会停止尝试。超时或丢失回执由同步器使用原始请求号核对，具体消息、连接上限和重连策略见[中继协议](remote-protocol.md)。

后续需在真实移动网络上覆盖双端 NAT、Wi-Fi 切换、电脑睡眠恢复和弱网。根据握手次数、首段延迟、转发流量和耗电，再决定是否引入连接复用、自动发现或打洞。

## 地址变化和断线恢复

| 现象 | 处理 |
| --- | --- |
| 手机从 Wi-Fi 切到移动网络 | [Tailscale 地址](https://tailscale.com/docs/concepts/ip-and-dns-addresses)通常不随物理网络改变。原 TCP 流仍可能断开。保持原配对，让手机重试并补读历史 |
| 电脑局域网 IP 变化，或从局域网改用 Tailscale | 若原来配对的是局域网 IP，手机不会自动改用隧道地址。能恢复原地址时，先核对待确认消息。再解除配对，按新地址重启监听并重新配对。旧端点已不可达时，从电脑撤销旧设备 |
| Tailscale 节点被删除重加、地址被管理员更改或端口变更 | 重新核对监听地址、两端策略和配对记录。原来使用 [MagicDNS](https://tailscale.com/docs/features/magicdns) 名称且仍能解析到可达地址、端口和指纹都未变时，可以沿用配对。Rust 监听仍需绑定当前 IP |
| 证书验证失败 | 核对目标服务、时钟与原数据目录中的 `mobile.sqlite`。换目录或换证书可能改变指纹。确认确为自己的电脑后再配对。换指纹会产生独立的手机聊天缓存 |
| 工作已接收但手机未看到结果 | 主机继续执行。手机使用原设备身份、请求号、Bot 和原文查重，按 `revision` 补齐变化。重新配对会获得新设备 ID，旧的待确认请求不会自动换身份重发。先查原工作，避免再次提交 |

## 常驻资源与续航

[手机同步器](../../android/app/src/main/java/dev/wthor/wtbot/DesktopSync.kt)最多同时同步 4 段私聊。空闲时 `changes` 最多等待 16 秒，前台收到空页后会重新建立 TLS 连接。单个持续空闲的前台私聊若每次都等满，按 `3600 ÷ 16` 估算约每小时 225 次长轮询，实际还受握手、网络延迟与更新频率影响。[订阅](../../runtime/src/client.rs)在没有新状态时约每 10 秒送一次心跳。连接超时为 10 秒，手机单次读取超时为 30 秒，失败后从 1 秒退避至最多 30 秒。系统通知默认网络切换或恢复访问时，手机立即打断旧的读取和重试等待。发送与停止请求保留原请求号，等待结果后再决定是否重试。

中继路径每次长轮询都重建一套 WSS 与内层 TLS。启用后台连接后，当前桌面私聊在后台常规长轮询收到空页会再等 44 秒，等满时估算每小时约 60 次查询。这个间隔可能推迟其他设备发起的消息。回到前台、发送或停止会打断等待，正在生成的回复直接走 `watch` 订阅。建议在实际弱网下对比逐请求建连与短时复用通道的握手次数、首段延迟和电量，给复用通道设置空闲回收时间。

WT-Bot 默认进入后台时释放同步连接。开启[后台连接](mobile.md#后台连接)后，前台服务保留当前桌面私聊和未完成的工作。离线时始终释放网络资源。系统 VPN 的生命周期独立，手机 VPN 和电脑侧服务仍可能运行。无需转发其他流量时不要启用出口节点，参见 [Tailscale 的耗电说明](https://tailscale.com/docs/reference/troubleshooting/mobile/battery-drains)。电脑上的配对和历史查询无需启动 Node.js。空闲回收 Node.js 也不会回收 `tailscaled`。

比较方案时，用同一手机、同一组消息和相近信号分别记录局域网、隧道直连和实际出现的中继路径。分开测量熄屏待机、前台空闲和连续聊天的电量、收发字节、首段延迟与断线恢复时间。电脑侧在[现有 PSS 和文件描述符记录](../runtime-resources.md#配对连接的长时间测试)外，另计 VPN 或中继进程。现有回环测试无法给出外网开销。

## 个人 Tailscale 配置

以下是独立部署选项，适合一台个人电脑和自己的手机。Tailscale 负责网络可达性，WT-Bot 继续独立配对。在家和出门都使用同一个隧道地址。家用路由器不需要把 WT-Bot 端口映射到公网。

### 1. 先接通两台设备

按 [Linux 安装说明](https://tailscale.com/docs/install/linux) 和 [Android 安装说明](https://tailscale.com/docs/install/android)安装 Tailscale，使用同一私有网络（tailnet）。Linux 采用默认的系统网络接口模式。Tailscale 文档列出的 Android 版本下限为 8.0，WT-Bot [当前构建](../../android/app/build.gradle.kts)要求 Android 9（API 28）及以上。首次登录可在电脑终端执行以下命令，已连接的电脑只需检查状态。

```sh
sudo tailscale up
tailscale status
tailscale ip -4
```

在手机确认 VPN 授权已生效，WT-Bot 未被[按应用分流](https://tailscale.com/docs/features/client/android-app-split-tunneling)排除。两端都已安装客户端时，无需配置子网路由器或出口节点。Android 每个用户或工作资料同时只能运行一个 VPN 服务，启动另一个会停掉当前服务。分流也不会增加可用的 VPN 数量。[Android VPN 生命周期](https://developer.android.com/develop/connectivity/vpn)和 [Tailscale 的 VPN 共存说明](https://tailscale.com/docs/reference/faq/other-vpns)给出了限制。

### 2. 限制可连接的设备

从设备列表确认手机和桌面的 Tailscale IPv4。建议在 tailnet 访问策略中只允许自己的手机访问桌面的 TCP 8765。下例是 `grants` 数组中的一条规则，示例手机为 `100.80.1.2`，桌面为 `100.80.1.3`。请替换为实际地址。

```json
{
  "src": ["100.80.1.2"],
  "dst": ["100.80.1.3"],
  "ip": ["tcp:8765"]
}
```

**检查已有的宽泛授权。** 新建网络可能仍有默认全放行规则。Grants 与兼容的 ACL 允许范围相加，单独追加上面的规则无法收窄已有权限。调整前要检查对其他服务的影响。桌面防火墙也应把这个端口限制在相应隧道接口和允许的来源。参见 [IP 选择器](https://tailscale.com/docs/reference/syntax/policy-file)、[端口授权](https://tailscale.com/docs/features/access-control/grants) 和 [规则合并方式](https://tailscale.com/docs/features/access-control/grants/grants-explained)。

### 3. 绑定固定端口

先按[构建指南](../../runtime/README.md#构建和启动)编译服务。已有本机或局域网进程时先正常退出，保留同一份数据目录。准备使用的模型凭据只交给启动服务的进程。下面两个终端都从仓库根目录开始，使用同一个普通用户。

终端一启动服务。电脑重启后也要等 Tailscale 地址就绪再启动，绑定失败时检查地址，避免改用 `0.0.0.0`。

```sh
cd runtime
bot=./target/release/wtbot-runtime
desktop_ip=$(tailscale ip -4) &&
  test -n "$desktop_ip" &&
  "$bot" serve --listen "$desktop_ip:8765"
```

终端二检查 `ss` 输出中的本地监听地址确实是电脑的 Tailscale IPv4，再生成邀请码。已使用自定义目录时，两边的 `"$bot"` 后都要加相同的 `--data-dir 路径`。如果 `list` 为空，先按[模型配置](pi-model.md)创建对应的 Bot，或使用默认 DeepSeek 入口执行 `"$bot" create reader`。

```sh
cd runtime
bot=./target/release/wtbot-runtime
ss -ltn 'sport = :8765'
"$bot" list
desktop_ip=$(tailscale ip -4) &&
  test -n "$desktop_ip" &&
  "$bot" pair --host "$desktop_ip"
```

在 Android 的「设置 → 桌面 Runtime」输入完整的 `wtbot1.` 配对码。只有最新一枚有效，5 分钟内用一次，服务重启后失效。请通过可信渠道传递，避免记录终端输出或截图。普通配对设备可读写这台电脑上**所有 Bot 的私聊**并停止工作。仅需要私聊时用默认权限。模型调用仍会把必要内容交给所配置的供应商。

### 4. 验证离开 Wi-Fi 后的路径

先在手机打开一个已有私聊，确认能读到历史。切换到蜂窝网络，确认 Tailscale 仍已连接，再打开同一私聊。电脑端在手机有流量时查看以下信息，第二条命令中的地址替换为手机的 Tailscale IP。

```sh
tailscale status
tailscale ping 100.80.1.2
tailscale netcheck
```

- `direct` 表示设备间直连。初始几次响应可能经过 DERP，等路径协商结束再判断。严格 NAT、运营商多层 NAT 或 UDP 被阻断时，可能持续显示 `relay`。配置过 Peer Relay 的网络还可能经另一台自有节点中转。中转多了一跳，首段延迟和吞吐需按实际网络测量。[连接类型](https://tailscale.com/docs/reference/connection-types)和 [CLI 诊断](https://tailscale.com/docs/reference/tailscale-cli)解释了状态字段。
- `netcheck` 反映执行命令这端的网络条件。`ping` 通也不能证明手机有权访问 TCP 8765，更不能证明 WT-Bot 配对成功。最终以手机实际读取历史、收到工作回执和回复为准。若组网也连不上，检查两端登录、[节点密钥有效期](https://tailscale.com/docs/features/access-control/key-expiry)和[网络出口限制](https://tailscale.com/docs/reference/faq/firewall-ports)。中继也需要能访问相应服务。
- 若手机丢失，先在桌面执行 `"$bot" devices`，再用 `"$bot" revoke 设备ID` 撤销应用凭据，同时从组网侧移除设备。两个授权相互独立。已缓存到手机上的历史不能靠撤权远程擦除。
