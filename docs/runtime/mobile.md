# Android 配对与私聊同步

[开发文档](../README.md) · [桌面服务构建](../../runtime/README.md) · [Android 构建](../../android/README.md) · [存储与恢复](storage.md)

**只给自己的手机扫码。** 配对后，手机能读写这台电脑上所有 Bot 的私聊，也能停止回复。多台手机共用电脑上的历史。桌面私聊只收发文字，手机上的本地示例、群聊、草稿和附件不会自动上传。

用安装包时按 [Windows](../../runtime/windows/README.md) 或 [Linux](../../runtime/desktop/README.md) 的窗口提示操作。想在手机上新建 Bot，生成二维码前先勾选「允许这台手机管理 Bot」。已配对的手机要增加权限，先确认待发消息已送达，再解除旧配对并用新码连接。

下面以 Linux 命令行局域网直连为例。跨网可以复用已有私网，或[通过中继连接](relay.md)。

## 连接个人电脑

1. 在 Linux 电脑上[构建 Runtime](../../runtime/README.md#构建和启动)，在手机上[安装客户端](../../android/README.md#构建与安装)。让手机能访问电脑选定的地址。以下以电脑的局域网地址 `192.168.1.20` 为例，操作时换成自己的地址。不要把监听端口转发到公网。
2. 可以先在[模型设置](../models.md)启用模型。下面的 `create reader` 示例用官方 DeepSeek，需给启动服务的进程配置 `DEEPSEEK_API_KEY`。用本机 Pi 线路时按[选择 Pi 模型](pi-model.md)配置服务与 Bot。发送时服务会把输入及所需上下文交给模型供应商，可能产生费用。未配置密钥仍可配对和查历史。默认启动不开放网络端口，已经启动本机模式时先退出该进程。

```sh
cd runtime
./target/release/wtbot-runtime serve --listen 192.168.1.20:8765
```

3. 在另一终端进入同一仓库。已有 Bot 可跳过创建，使用 `list` 检查列表。用模型库时运行 `"$bot" models`，给 `create reader` 加上 `--provider` 和 `--model` 指定对应的服务和模型 ID。若启动时设置了 `--data-dir`，其余命令也要在子命令前传相同目录。

```sh
cd runtime
bot=./target/release/wtbot-runtime
"$bot" create reader
"$bot" pair --host 192.168.1.20 --qr
```

4. 在手机侧栏打开「设置 → 桌面 Runtime → 扫描二维码」。首次使用需要相机权限。核对电脑地址、端口和指纹摘要后点「配对电脑」，然后选择 `reader`。如果终端折行、相机不可用或不想授予权限，去掉 `--qr` 重新生成文本码，经可信渠道复制完整的 `wtbot1.` 配对码到手机。扫码只填入配对码，不会自动连接。若建立连接时中断，配对页会暂时保留配对码。检查网络后可再次点「配对电脑」。退出配对页或配对成功后清除输入，配对码不会写入本地存储。
5. 配对码只有最新一枚有效，5 分钟过期，用一次即失效。重启服务也会使未使用的码失效。已配对设备在原目录、地址和端口下可重连。不要把码、设备令牌或私钥写进日志、工单或仓库。

**管理 Bot** 需要电脑额外授权。在第 3 步使用 `"$bot" pair --host 192.168.1.20 --qr --manage-bots`。此设备可以新建和编辑全部 Bot，读取系统提示词和选择模型。普通设备与升级前已配对设备保留私聊权限。若要更改权限，先核对待确认消息，解除旧配对后再用新码连接。操作说明见[Bot 配置与 Android 管理](bots.md)。

**解除配对**会尝试撤销本机授权，删除手机连接凭据，保留草稿和近期记录。手机离线、遗失、地址变化或应用数据被清除时，在原电脑查看设备列表并撤销相应 ID。若配对中途断线，检查有无刚创建但手机未保存的设备。保持 TLS 监听开启才能执行下列设备管理命令。

```sh
"$bot" devices
"$bot" revoke "替换为上一步列出的设备ID"
```

撤销后旧令牌失效，活动订阅会断开。撤销不会删除其他设备已经保存的历史，也不会取消主机已接收的工作。每台电脑最多授权 32 个设备。电脑地址变化时，可解除后使用新地址重新配对。同一电脑的私聊缓存按证书指纹和 Bot ID 识别。换证书会创建独立的缓存。

## 消息的生命周期

- Android 将每个 Bot 的草稿和最多 32 条未发送消息保存到本机。发送的是非空纯文本，包含 `text` 字段和 JSON 转义后的输入对象最多 256 KiB。已排队的追问可编辑和撤回。
- 准备外发时，手机冻结队首的设备 ID、请求号和原文，等包含这份状态的 `AtomicFile` 快照写入成功。Rust 在接收事务内按设备和私聊分配序号，持久提交后才回执。每个私聊同时只有一个请求等待回执。
- 在线私聊空闲时，首条消息直接进入待确认状态，气泡在回执前后保持相同的布局标识。等待超过 600 毫秒时在气泡旁显示小钟，失败后可点红色图标重试。排队的追问在输入框上方只占一行，点开可逐条编辑和撤回。连接授权失效和旧设备的遗留消息仍有单独提示。
- 回执丢失时用相同设备、请求号、Bot 和原文重试。主机先查重，返回原工作或报告冲突。重新配对获得新设备身份后，手机不会以新身份重发旧的待确认请求。查看「桌面历史记录」时可以按原设备、请求号和原文核对。确认不再等待时可手动放弃本地待确认记录。
- 回执前停止会用原请求发出 `withdraw`。即使撤回先到，主机也会写入已停止记录，避免迟到的原消息再次执行。已有工作按 `workId` 停止。如果点击时屏幕仍显示待确认消息，而回执已经合并，按原设备、请求号与原文定位同一条工作，避免误停下一条。停止意图先持久化，已完成的真实结果优先，草稿和后续追问不变。
- 首次进入加载最近一页，随后按 `revision` 补齐变化，按 `position` 排列。单条回执和进度不会跳过其他设备的更新。流式正文按 `(epoch, seq)` 替换当前快照，终态按 `workId` 合并。进度不写入手机历史。
- 手机同步当前私聊并处理待发和停止，前后台共用最多 4 个名额。连接失败时从 1 秒退避至最多 30 秒，授权失效需要重新配对。其他私聊在打开时补齐，当前没有全量后台推送。
- 目录每页 128 个 Bot，手机本轮最多发现 512 个。首屏和增量每次最多 32 条，每段私聊缓存最近 64 份工作或 2 MiB 的正文。未结算工作和当前阅读锚点优先保留，可能超出这个窗口。详情里的「桌面历史记录」按每页 20 条单独查询。
- 回复统计默认收起，长按回复可查看，在「设置 → 显示回复统计」可开启常显。耗时从主机接收到结算，包含主机排队和恢复，不含手机离线等待。最终助手消息提供有效计数时，另显示 `usage.totalTokens`。这是本次助手消息的用量，不能用来汇总重试、压缩或推断账单。旧回复和离线 faux 没有这个计数。

## 后台连接

配对后，在「设置 → 桌面 Runtime → 后台连接」开启。默认关闭，关闭时退到后台就断开同步。开关只对当前电脑和本次配对生效。Android 13 及以上首次开启时会申请[通知权限](https://developer.android.com/develop/ui/views/notifications/notification-permission)。为了让用户能从通知栏随时停止，WT-Bot 在通知不可用时只允许前台聊天。可以到「通知设置」允许通知，再打开开关。

| 操作或状态 | 手机行为 |
| --- | --- |
| 打开桌面私聊，或存在要发送、确认、停止的请求和未完成的回复 | 应用在界面可见时启动[远程消息前台服务](https://developer.android.com/develop/background-work/services/fgs/service-types)。通知不展示消息、Bot 名称、地址或凭据 |
| 切换应用、熄屏或关闭聊天页面 | 保留当前桌面私聊的增量读取，继续处理未完成的工作。切到本地会话且没有桌面任务时释放服务。群聊和本地会话不会上传 |
| 开启离线模式 | 释放同步连接和服务，保留开关和队列。回到应用并恢复在线后再按需启动 |
| 点通知「停止后台连接」或关闭开关 | 关闭本次配对的后台连接。界面仍可见时继续前台同步。已经交给电脑的工作不会被取消，停止生成需在聊天中操作 |
| 解除配对、授权失效、证书或协议校验失败 | 停止后台连接并关闭开关。目录 ID 重复、消息缺字段和状态非法都视为协议错误。核对问题后再启用 |
| 系统关闭应用通知或桌面私聊通知渠道 | 收到通知设置变更广播后复查。服务运行期间另每分钟复查一次，通知不可用时关闭后台连接 |

[桌面连接服务](../../android/app/src/main/java/dev/wthor/wtbot/DesktopConnectionService.kt)和界面共用一个 [ChatModel](../../android/app/src/main/java/dev/wthor/wtbot/MainActivity.kt)、一个写入队列和一组 [DesktopSync](../../android/app/src/main/java/dev/wthor/wtbot/DesktopSync.kt) 任务。最后一个界面和服务都退出后，等待剩余快照保存，最多 5 秒，再取消协程。失败后沿用已落盘请求和主机历史恢复。空闲查询会[降低频率](remote-access.md#常驻资源与续航)，流式回复仍使用原有订阅。

服务遵循 Android [前台服务启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)，没有开机自启、定时拉起或常驻唤醒锁。[Doze](https://developer.android.com/training/monitoring-device-state/doze-standby) 和厂商省电策略仍可能暂停网络。进程被终止后，下一次打开应用时按配对和开关恢复，按原请求号和游标补读。电脑已接收的工作可以独立完成。

## 设备身份与传输

[配对实现](../../runtime/src/mobile.rs)将证书、私钥与设备记录放在主机私有目录的 [mobile.sqlite](../../runtime/src/mobile/storage.rs)。目录权限为 0700，数据库为 0600。主机只存设备令牌和手机中继接入凭据的摘要。Android 从配对码取得直连地址或中继路由、桌面证书 DER 的 SHA-256 指纹和一次性密钥。[传输层](../../android/app/src/main/java/dev/wthor/wtbot/RemoteWire.kt)在发送任何配对或业务凭据前核对指定的自签证书、有效期和签名，信任依据是配对指纹。手机用 [Android Keystore](../../android/app/src/main/java/dev/wthor/wtbot/RemoteClient.kt) 加密凭据并独立存入 `noBackupFilesDir/remote-device.v1`。聊天缓存仍在应用私有的 `conversations.json` 中。

对于使用公信证书的中继，Android 在[外层 WSS 连接](../../android/app/src/main/java/dev/wthor/wtbot/RelayWire.kt)中优先使用随包的 Conscrypt，按系统信任库验证证书并核对域名。仅在设备无法加载该库时使用系统 TLS 实现。握手失败不会切换实现或跳过校验。自签名中继、内层桌面连接和局域网直连仍按各自的证书指纹校验。

[网络入口](../../runtime/src/client/network.rs)与本机管理命令分开。每个 TLS 连接提交一个请求，每帧使用 4 字节大端长度和 UTF-8 JSON。请求上限 512 KiB，回复单帧上限 8 MiB。配对、订阅及长轮询请求最多 4 KiB。每台主机最多 16 条手机连接，其中长轮询和订阅合计最多 8 条。长轮询休眠时释放数据库和历史页额度。查历史和配对都不会启动 Node.js。

首个请求使用 `{"command":"pair","secret":"…","name":"…"}`，成功返回 `deviceId` 和 `token`。使用 `wtbot2.` 邀请时还会返回新的 `relayAccess`，替换仅用于邀请的接入凭据。后续请求采用 `{"token":"…","request":{"command":"list"}}`。服务端根据令牌决定设备身份和管理权限。返回帧为 `{"data":…}` 或 `{"error":"错误码"}`。签发邀请码、列出设备和撤销其他设备仍只允许本机执行。

| command | 参数 | 行为 |
| --- | --- | --- |
| `list` | 可选 `after` | 按 ID 升序列出 Bot |
| `botCatalog` | 可选 `after` | 公开目录与本机权限，仅管理设备附带模型选项。配置中继时附 `relayUrl` |
| `relayAccess` | 无 | 已认证的直连设备申请或轮换自己的中继凭据，返回完整路由。中继内禁止此操作 |
| `getBot`、`saveBot` | 分别传 `bot`、`profile` | 要求管理权限，详见[消息与字段](bots.md#消息与字段) |
| `send`、`withdraw` | `bot`、`requestId`、`text` | 查重后接收或撤回，返回持久工作 |
| `get`、`stop` | `id` | 查询或停止指定工作 |
| `watch` | `id` | 推送工作状态、临时正文和心跳。终态后关闭连接 |
| `history` | `bot`、`limit`、可选 `before` | 按位置倒序分页，下一页传当前页最小位置 |
| `changes` | `bot`、`after`、`limit`、可选 `waitMs` | 按持久版本升序补齐，最多等待 16 秒。空页保持游标 |
| `unpair` | 无 | 撤销当前令牌 |

## 专用模拟器联调

先完成 [Runtime 发布构建](../../runtime/README.md#构建和启动)，确保只有可重置、未配对的专用 Android 模拟器连接到 adb，且软键盘可正常弹出。从仓库根目录执行以下命令，把示例序列号换成 `adb devices` 列出的模拟器。脚本只接受显式提供的模拟器序列号。

```sh
adb devices
(cd android && ./gradlew installDebug installDebugAndroidTest)
cd runtime
node worker/test/mobile.ts emulator-5554
node worker/test/mobile.ts emulator-5554 --relay
```

[联调脚本](../../runtime/worker/test/mobile.ts)在独立临时目录启动发布版服务，使用本地 faux 回复，不读取个人会话或模型密钥。直连通过 `10.0.2.2` 访问开发机回环地址。加 `--relay` 时另启独立 WSS 中继，以临时 adb reverse 映射让手机和电脑都能用证书中的 `127.0.0.1`。测试先在电脑不监听手机端口时运行，消息落库后重启中继，检查重新注册、补读、停止和授权。随后重启桌面并同时开启两条路径，验证旧直连设备增补中继、轮换凭据、直连失败回退和双路撤权。测试参数通过 adb 传入，只用临时服务生成的配对码。每次运行结束后清理服务和临时目录。

1. [传输联调](../../android/app/src/androidTest/java/dev/wthor/wtbot/RemoteClientTest.kt)检查配对、重读凭据、发送、订阅、解除配对和拒绝旧凭据。
2. [界面联调](../../android/app/src/androidTest/java/dev/wthor/wtbot/DesktopUiTest.kt)检查默认断开、开关、离线排队、Activity 重建、退到后台完成回复、通知栏停止、恢复后只交付一次、停止生成时保留草稿和群聊。
3. 直连界面测试通过本机 TCP 转发器传递加密流量。主机提交第一条界面消息后，在回执返回前切断全部转发连接，短暂拒绝重连。`--relay` 路径在提交后重启测试中继。两条路径都核对工作条数、状态、Pi 提交 ID 和设备撤销情况。
4. [管理联调](../../android/app/src/androidTest/java/dev/wthor/wtbot/BotManagementUiTest.kt)使用单独的管理码新建 Bot、修改提示词与模型，重建页面后制造版本冲突。检查文字头像、图片裁剪、缩略图上传与回读、恢复默认头像，并核对原有草稿和群聊。
5. [熄屏联调](../../android/app/src/androidTest/java/dev/wthor/wtbot/DesktopBackgroundTest.kt)在无锁屏密码的专用模拟器上运行。脚本会调整调试包通知权限，检查无权限时仍可前台聊天。开始回复后切到本地会话，销毁最后一个 Activity 并熄屏，从磁盘校验终态和草稿，再检查服务回收、重新打开与解除配对。结束时唤醒模拟器。

2026-12-19 在 Android 16（API 36，x86_64，Pixel 6 模拟器，Gboard）与本机 Linux 发布构建上完成首轮前台联调。测试产生三条工作和三个不同的 Pi 提交，前两条完成，第三条主动停止，三次解除配对后设备列表为空。这组离线测试覆盖模拟器到主机的回环网络。另有[线上模型联调记录](pi-model.md#android-线上联调)，两组都未覆盖真机 Wi-Fi 切换。

同日在专用模拟器运行 `--relay` 联调。桌面只开出站 WSS 时完成配对、正文传输、停止和 Bot 管理。主动重启中继后，已落库的请求恢复为同一份工作。三条工作分别完成、完成、停止，对应三个不同的 Pi 提交。随后为原直连设备启用中继并轮换凭据，保留设备 ID，验证直连端口拒绝连接时改走中继，撤权后两路均拒绝请求。外层中继证书和内层桌面证书分别以错误指纹测试，均被拒绝。上述联调通过 adb 传入临时文本码。两种新版邀请的终端二维码另用解码器核对过，未用真机拍摄。

[独立 Rust 测试](../../runtime/src/relay/tests.rs)使用真实 WSS 和内层 TLS，覆盖注册密钥错误、失效邀请、通道内设备令牌错误、多帧传输和重连。将测试订阅额度设为 1，保持一次 16 秒长轮询时，第二次长轮询返回 `busy`，查询 Bot 仍成功。模拟手机直接断开后，在 2 秒内观察到所有通道与订阅名额恢复。此时限是回环回归测试的观察窗口。

同日单独验证了[扫码配对](../../android/app/src/main/java/dev/wthor/wtbot/PairScanner.kt)。分别用普通码和管理码检查终端输出的二维码能否解码，再将管理码的黑白网格作为虚拟后置相机的输入。拒绝相机权限后仍保留文本框和提示。允许一次后，完整对准扫描框的二维码可填入。在点击「配对电脑」之前主机设备数为 0。点击后出现「新建 Bot」与编辑入口，主机记录一台管理设备，Node 没有启动。解除后设备数归零。虚拟相机早期尝试存在画面裁切和识别失败，未验证真实屏幕、镜头对焦和弱光环境。

长期资源采样见[配对连接的长时间测试](../runtime-resources.md#配对连接的长时间测试)。

### 后台连接实测

2026-12-20 在专用 Pixel 6 模拟器（Android 16，API 36，x86_64）使用本机 Linux 发布构建和 faux 模型。直连与 WSS 两轮均在 Activity 停止后收到完整回复。分别丢弃直连回执和重启中继，原请求都只提交一次。两轮均验证了通知栏停止、离线暂停、无通知权限时保留前台聊天，以及销毁最后一个 Activity 并熄屏后保存回复、保留草稿、释放服务与会话。这些测试使用本机回环网络。

另用 `-PsideBySide assemblePreview` 生成的独立安装包，关闭测试框架后通过界面配对。桌面只在回环地址监听，手机通过 `10.0.2.2` 直连。

| 检查 | 观察 |
| --- | --- |
| 空闲桌面私聊按 Home 后熄屏 | 用 `dumpsys power` 和 `dumpsys activity services` 确认熄屏和前台服务状态。以按 Home 并发出熄屏指令后为起点，桌面 `ss` 在约 15.4 秒看到连接释放，59.7 秒再连，76.1 秒释放。期间 `status` 的 `workerPid` 为空，`openSessions` 为 0 |
| 空闲等待期间恢复 | 唤醒并解除模拟器键盘锁后，从启动应用到再次观测到 TLS 端口的已建立 TCP 连接约 0.82 秒。该计时含启动命令和采样开销 |
| 手机内存 | 熄屏期间约每 5 秒用 `dumpsys meminfo dev.wthor.wtbot.preview` 采样一次，共 13 次。整个应用进程的 PSS 中位数 55.4 MiB，范围 55.2–55.5 MiB。该值包含缓存的界面，不能据此估计服务独占开销或长期增长 |
| 执行中强制停止应用 | 主机记录进入 `admitted` 后强制停止应用。应用进程保持停止，主机结算为 `done`。重新打开可见完整回复，数据库仍为一条工作、同一份 Pi 提交 |
| 主机撤权 | 应用退到后台后撤销该模拟器设备，手机服务和连接退出，回到界面后未重新连接 |

本轮没有在真机上运行新增服务，未测厂商冻结、深度休眠、整夜耗电或蜂窝网络待机。下文真机数据来自此前的前台联调。

## 真机蜂窝网络与公网中继

2026-12-20 使用一台 Android 16 真机（API 36）、Linux 发布构建、独立的 WSS 测试中继与 Caddy 2.11.3。桌面仅出站连接，未启用手机监听端口。手机保留 Wi-Fi 用于无线 ADB，未设置端口映射。调试包通过 [Android 网络绑定接口](https://developer.android.com/reference/android/net/ConnectivityManager#bindProcessToNetwork(android.net.Network)) 单独使用已验证的蜂窝网络，排除 Wi-Fi 和 VPN，并在开始和结束时重新核对。公网代理的 WT-Bot 路径观察到两个不同的来源地址。

[真机测试](../../android/app/src/androidTest/java/dev/wthor/wtbot/CellularRoute.kt)从前台 MainActivity 取得实际 ChatModel，使用应用的配对、草稿、落盘队列、DesktopSync、TLS 和历史合并逻辑。它直接驱动应用状态，不模拟键盘或扫码。最初界面自动化受系统跳转限制，纯后台测试进程被手机冻结。最终测试在调试版前台运行，未更改系统省电设置。

两轮都在检测到桌面新增持久工作后，仅停专用中继约 4 秒再启动，保持桌面调度和 Caddy 运行。手机观察到连接错误，未手动重新配对或重发。以下时刻相对于该轮测试启动，来自本机脚本对工作表和服务状态的采样。

| 观测项 | 离线模型 | Pi 线上模型 |
| --- | ---: | ---: |
| 首次见到工作 | 3.600 s | 4.636 s |
| 桌面首次显示中继不可用 | 3.680 s | 4.711 s |
| 第一条工作完成 | 4.791 s | 6.199 s |
| 桌面再次显示在线 | 11.164 s | 12.792 s |
| 最终结果 | 第一条完成，第二条停止，草稿保留 | 1 个请求、1 条工作、1 份 Pi 提交，回复为预期的虚构代号 |

通过 Pi 接入线上模型，本轮只发一条虚构文本，输入 54 token，输出 48 token。两轮均确认发送队列已清空、测试设备已撤权。8.081 秒是线上测试中两次桌面状态采样之间的时间，含重连退避。它不代表手机端的精确恢复时间，也不承诺模型供应商侧只计费一次。测试覆盖中继进程中断，未切断 SIM 信号、切换基站或测试长时间后台保活。

### 复测入口

手机须使用未配对的独立 debug 包，并已安装对应的 androidTest 包。只运行下述单项测试，不要在日常使用的手机上跑会清空资料的整套设备测试。仅调试包增加网络查询和请求权限。使用自己的隔离桌面目录、中继和测试 Bot。避免在有人使用的中继上制造中断。

```sh
# 第一终端。预先设置 serial、bot 和 data。offline 使用 faux 的 reader。
adb -s "$serial" shell run-as dev.wthor.wtbot.debug mkdir -p cache
"$bot" --data-dir "$data" pair --relay |
  adb -s "$serial" shell -T "run-as dev.wthor.wtbot.debug sh -c 'umask 077; cat > cache/wtbot-cellular.invite'"
adb -s "$serial" shell am instrument -w -e wtbotCellular offline \
  -e class dev.wthor.wtbot.RemoteClientTest \
  dev.wthor.wtbot.debug.test/androidx.test.runner.AndroidJUnitRunner
```

在第二终端等测试进程读走临时码后启动同一调试包的前台页面。

```sh
adb -s "$serial" shell am start -W -n dev.wthor.wtbot.debug/dev.wthor.wtbot.MainActivity
```

在受控环境单独注入故障。核对测试输出中的 `observed interruption=true`、桌面连接状态变化、工作数和提交数。没有注入中断时只验证正常通信。将 `offline` 换为 `live` 会让已配置线上模型的 `android-live` Bot 发送一条测试消息，可能产生费用。仅在明确需要时启用。测试结束后核对 `devices` 为空，如测试被中止，请在桌面撤销残留的测试设备。
