# Bot 配置与 Android 管理

[开发文档](../README.md) · [设备配对](mobile.md) · [会话与工作](storage.md) · [模型设置](../models.md)

每个桌面 Bot 以稳定的 `botId` 对应一段私聊。手机用主机证书指纹和 `botId` 定位它。显示名、头像、提示词和模型都可以调整，改动不应另建聊天、移动旧消息、清空草稿或更改已接收工作的配置。

## 管理权限

配对设备默认可读写私聊、停止回复、查看公开目录。生成配对码前，在电脑窗口勾选「允许这台手机管理 Bot」，或在本机终端使用 `pair --manage-bots`，即可额外授予管理权。权限随一次性邀请保存在主机内存，配对后写入设备登记库。升级不改变已有授权，撤销设备同时撤销管理权。手机不能在请求中申请提升权限。

管理设备可以查看和修改系统提示词、选择桌面允许的模型。模型密钥、地址、命令、工具、目录路径和扩展不进入这组接口。切换供应商可能会把已有会话的上下文发送给新的供应商。应只向信任的设备授予权限。

## 使用方式

按[设备配对](mobile.md#连接个人电脑)启动服务。在电脑上运行 `wtbot-runtime pair --host 192.168.1.20 --manage-bots --qr`，将示例地址换成手机能访问的地址。在 Android 的「设置 → 桌面 Runtime」中扫码并确认。授权后出现「新建 Bot」和编辑入口。也可以从已存在的私聊详情进入「管理 Bot」。其他设备上刚创建的 Bot 可通过「重新连接」刷新。

终端可独立管理同一台主机。在 `runtime/` 下使用以下命令，假设已经配置官方 DeepSeek 入口且暂时没有 `reader`。

```sh
bot=./target/release/wtbot-runtime
"$bot" models
"$bot" create reader --display-name '研读助手' --avatar '📚' --instructions '用中文回答。'
"$bot" get-bot reader
"$bot" edit reader --version 1 --thinking high --instructions '用中文回答，说明判断依据。'
"$bot" bot-catalog
```

`edit` 基于指定版本修改部分字段，`--version` 要取自编辑时读到的版本。创建和编辑不会调用模型。命令行参数可能进入 shell 历史，勿在提示词中放密钥。管理页上的提示词只在当前编辑页面的内存中保留，可以跨 Activity 重建。离开未保存的编辑页面时会提示放弃修改。并发编辑导致冲突时，手机保留用户更改并合并其他设备改动的独立字段，重叠部分逐项选择，再由用户确认保存。

## 桌面控制可选模型

| 启用条件 | 供应商与模型 | 界面提供的思考强度 |
| --- | --- | --- |
| 在[模型设置](../models.md)中勾选「手机可选」 | `wt:服务名·地址与协议摘要` 下的模型 ID | default 和启用的档位 |
| Windows 快速连接单个兼容接口 | `pi:desktop-摘要` 下的指定模型 | default |
| 服务获得 `DEEPSEEK_API_KEY` | `deepseek` 下的 `deepseek-flash`、`deepseek-v4-pro` | 前者为 default、off、low、high，后者为 default、off、high |
| 启动时设置 [WTBOT_PI_MODEL](pi-model.md) | `pi:供应商名` 下的指定模型 | default、low、medium、high |
| 独立离线测试设置 `WTBOT_TEST_FAUX=1` | `faux` 下的 `faux-1` 和 `faux-2` | default |

Rust 从启动选项和本地模型库生成目录，刷新时不会请求供应商。Pi 文件在执行进程打开会话时才读取。自定义模型最终能否使用某个思考强度，取决于该模型的能力、Pi 适配器及供应商。切回 default 会撤销上次指定的强度。模型库里的 Bot 覆盖优先于模型默认值。出于本机脚本兼容性，`create` 仍允许无密钥预建官方 DeepSeek Bot。手机保存和终端 `edit` 只能选目录内的模型。

## 消息与字段

使用现有的 TLS 请求和响应封装，独立保留旧的 `list` 命令。

| 请求 | 成功结果 |
| --- | --- |
| `botCatalog`，可选 `after` | `{canManage,bots,models}`，移动协议可选 `avatarImages` 和 `relayUrl`。按 ID 升序，每页最多 128 个公开条目，下一页传本页最后一个 ID。普通设备的 models 为空 |
| `getBot`，传 `bot` | 指定 Bot 的完整管理资料，只允许管理设备 |
| `saveBot`，传 `profile`，可选 `avatarImage` | 主机校验并提交后返回最新资料，只允许管理设备 |
| `getBotAvatar`，传 `bot` 和 `avatarId` | 当前 JPEG 缩略图的标准 Base64 字符串，所有已授权设备可读取 |

公开条目包含 `botId`、`displayName`、`avatar`、`version`，有图片时另带 `avatarId`。模型条目包含 `provider`、`modelId` 和可用 `thinking` 值的数组。管理资料为下面的扁平对象。示例中版本 0 表示新建。

```json
{
  "botId": "reader",
  "displayName": "研读助手",
  "avatar": "📚",
  "version": 0,
  "provider": "deepseek",
  "modelId": "deepseek-flash",
  "instructions": "用中文回答，说明判断依据。",
  "thinking": "default"
}
```

- 手机新建 ID 使用 1 到 64 个 ASCII 字符，首字符为字母或数字，其余可含点、下划线和连字符。已有 ID 保持不变。显示名去首尾空白后为 1 到 64 个 Unicode 码点，头像为 0 到 8 个码点的文字或 emoji，均不含控制字符。
- 提示词最多 32 KiB UTF-8，保留换行和缩进，不允许 NUL。旧配置默认使用 ID 作为显示名、空头像和 `default` 思考强度。
- 新建时版本传 0，编辑时传打开页面时的版本。主机按同一事务中的最新版本检查并追加。相同目标重复提交不再追加版本，版本落后且内容不同返回 `version_conflict`。新建遇到 ID 冲突时保留当前内容，提示更换 ID。其他错误包括 `forbidden`、`invalid_request`、`model_unavailable`。
- 服务端接收消息时固定配置版本。已经排队或执行中的工作以及中断恢复使用原版本。仍在手机本地排队的内容在主机接收时才确定版本。下一条新工作由 Pi 应用新的提示词、模型和思考配置。已发消息和原始上下文保留。
- 当前工作空间保持 `default`，工具和扩展列表为空。文件访问、长期记忆、Skills、MCP、群聊执行和任意路径授权另行设计。

## 图片头像

![从详情页选择照片、拖动裁剪并保存到桌面 Bot](../images/bot-avatar.webp)

在 Android 0.6.0 打开「对话详情」，点大头像右下角的相机标记，或进入「管理 Bot」。选择图片或拍照后可拖动、捏合、用滑杆放大与重置。点「使用头像」只修改当前草稿，点「保存」才上传。未设置头像时按 Bot ID 生成风景图。文字头像保留最多 8 个码点，小图按完整字素显示首字。已有文字和 emoji 仍可编辑。

- 新版 Runtime 在移动端目录返回 `avatarImages: true`。旧桌面未提供此能力时，手机仍可保存原有字段，图片入口提示升级。其他已配对设备在重新读取目录时获得最新标识，也可以点「桌面连接」的刷新按钮。
- 选择的图片在手机解码时将长边限制为 1024 像素。预览和导出采用同一裁剪区域。只上传重新绘制的 256 × 256 RGB JPEG，最多 64 KiB。原图、文件路径和拍摄元数据不随请求发送。
- 更新图片时，`profile.avatar` 为空，`profile.avatarId` 是 JPEG 的 SHA-256 小写十六进制摘要，`saveBot.avatarImage` 为标准 Base64。沿用原图只需带原标识。更新为文字或恢复默认时显式传空的 `avatarId`，不传图片。旧客户端省略标识且未填头像时，按提交的基础版本保留图片。重试不会重复生成版本，也不会覆盖其他设备后续换的头像。
- 主机只在验证管理授权后解码，核对大小、格式、尺寸和摘要，再按配置版本原子保存。图片和文字按同一字段处理并发冲突。每个 Bot 只保存当前缩略图，旧标识请求返回 `version_conflict`。目录、历史、工作进程 IPC 和模型输入均不携带图片。
- 手机按需加载缩略图，校验摘要和尺寸。最多两个并发读取，内存最多 12 张约 3 MiB，私有磁盘缓存最多 192 份约 12 MiB。移除缓存不会影响聊天内容。再次联网可按标识重新读取。
