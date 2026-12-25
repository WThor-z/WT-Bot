# 使用 Pi 配置中的模型

[开发文档](../README.md) · [桌面构建](../../runtime/README.md#构建和启动) · [Android 配对](mobile.md) · [资源管理](../runtime-resources.md)

如果你想一次添加多个模型，直接在[模型设置](../models.md)里导入 `models.json`。这篇说明适合在 Linux 上复用现有文件，只让服务读取其中一个模型。两种方式都无需安装 Pi CLI。

## 文件示例

默认路径为 `~/.pi/agent/models.json`。已有文件时，核对服务名、协议和模型 ID 即可。下面的地址和密钥都是示例。真实文件含有明文密钥，请限制文件权限为 `0600`。

```json
{
  "providers": {
    "example-provider": {
      "api": "openai-completions",
      "baseUrl": "https://api.example.org/v1",
      "apiKey": "replace-with-your-own-key",
      "models": [
        { "id": "example-chat-model", "contextWindow": 65536, "maxTokens": 4096 }
      ]
    }
  }
}
```

## 启用模型

先在 `runtime/` 目录构建发布版。示例使用虚构的供应商名 `example-provider` 和模型 ID `example-chat-model`，请在两个终端和联调命令中统一换成本机配置中的精确值。首次验证建议使用单独的数据目录。

```sh
bot=./target/release/wtbot-runtime
data=$(mktemp -d)
printf '本次数据目录 %s\n' "$data"
WTBOT_PI_MODEL='example-provider/example-chat-model' \
  "$bot" --data-dir "$data" serve --listen 127.0.0.1:0 --idle-seconds 15
```

另开终端进入同一目录，按启动时打印的路径设置 `data`。只在准备调用线上模型时执行 `ask`。

```sh
bot=./target/release/wtbot-runtime
data='替换为上一步打印的数据目录'
"$bot" --data-dir "$data" create reader --provider 'pi:example-provider' --model example-chat-model
"$bot" --data-dir "$data" ask reader '记住虚构的旅行代号银杏-4732，目的地是泉州。请回复代号。'
"$bot" --data-dir "$data" status
"$bot" --data-dir "$data" history reader --limit 1
```

- `WTBOT_PI_MODEL` 只对 `serve` 生效。创建时 `--provider` 采用 `pi:供应商名`，`--model` 保留原始 ID。默认的官方 DeepSeek 入口独立使用 `DEEPSEEK_API_KEY`。指定的 Pi 模型无法读取时不会回退到其他线路。
- 默认读取 `~/.pi/agent/models.json`。设置了 `PI_CODING_AGENT_DIR` 时使用该绝对目录下的 `models.json`。该文件需为不超过 2 MiB 的普通文件。当前支持直接配置的 API key，不执行命令、不展开环境变量，暂不支持额外请求头、逐模型地址和自定义兼容选项。
- [Rust](../../runtime/src/worker.rs) 仅在启用时将选择器和文件路径交给子进程。[TypeScript](../../runtime/worker/src/pi-model.ts) 在首次打开对应会话时读取配置，缓存选定的 provider 至该进程退出。更新凭据后可重启服务使其生效。业务配置只保存供应商、模型 ID 和凭据引用。不要提交 Pi 配置、配对码、会话数据库或模型密钥。
- 模型通过现有 [ModelGate](../../runtime/worker/src/models.ts) 获取执行许可。上下文和单次输出上限分别取本地上限 131,072、16,384 token 与模型配置中的较小值。只交付可见正文和可选的 token 计数。Pi 中的费用字段没有配置该供应商的单价，不能用作账单。
- 上例只在本机回环地址监听，端口自动分配。需要真机连接时改用手机可访问的固定地址和端口，参见[配对指南](mobile.md#连接个人电脑)。服务默认空闲回收时间为 300 秒，上例为便于复测设成 15 秒。

## Android 线上联调

仅在全新、未配对的专用模拟器上运行，并使用独立测试数据目录。按[模拟器联调步骤](mobile.md#专用模拟器联调)安装两份调试 APK。将序列号改为专用模拟器的实际值。在上一步的第二个终端执行下列命令。

```sh
"$bot" --data-dir "$data" create android-live --provider 'pi:example-provider' --model example-chat-model
invite=$("$bot" --data-dir "$data" pair --host 10.0.2.2)
adb -s emulator-5554 shell am instrument -w -e wtbotLiveInvite "$invite" \
  -e class dev.wthor.wtbot.DesktopUiTest dev.wthor.wtbot.debug.test/androidx.test.runner.AndroidJUnitRunner
unset invite
"$bot" --data-dir "$data" devices
```

[界面测试](../../android/app/src/androidTest/java/dev/wthor/wtbot/DesktopUiTest.kt)使用独立参数 `wtbotLiveInvite` 显式开启，会发送两条虚构消息。第一条验证断线排队、Activity 重建、恢复后只交付一次和回复显示。第二条验证已提交后停止、保留草稿。结束后检查设备授权已撤销。普通 Gradle 测试与[本地模拟器脚本](../../runtime/worker/test/mobile.ts)均不启用线上请求。

## 2026-12-19 实测

使用 Linux 发布版 Rust 服务、Node.js 26.5.0、Pi Durable 1.10.0 和 Pi 配置中的线上模型。Android 端为 Pixel 6 模拟器，Android 16（API 36），Gboard，经 TLS 连接到开发机。仅使用合成数据。下表按主机业务库的接收和终态时间计算，排除了手机离线等待。

| 操作 | 输入 token | 主机用时 | 结果 |
| --- | ---: | ---: | --- |
| 首次发送旅行代号 | 72 | 2.003 秒 | 答对代号 |
| Node 空闲退出后追问 | 112 | 19.758 秒 | 找回代号与目的地，收到 13 次可见正文更新 |
| 独立私聊查 1,024 条记录 | 8,276 | 1.676 秒 | 找到指定编号对应的 8 位数值 |
| 手机离线排队并重建页面 | 54 | 1.671 秒 | 只接收一次，界面显示正确的测试代号 |
| 手机停止下一条回复 | 未结算 | 1.459 秒 | 主机记录 stopped，Pi 记录 aborted，草稿保留 |
| 重启整个桌面服务后查 4,096 条记录 | 33,108 | 4.364 秒 | 同时答对新记录数值、原代号与目的地 |

6 条工作按会话和提交编号核对，5 条完成、1 条主动停止。4 条命令行消息都以原请求号重试并返回相同工作编号。已完成的主机回复与 Pi 对应助手记录中的可见正文一致。第二轮从启动发送命令到第一次观察到可见正文为 18.960 秒，包含启动、历史恢复和模型处理等时间，无法据此分解供应商端延迟。

另用支持 Bot 管理的发布构建单独测试 1 条合成请求。先创建初始配置，再用 `edit` 更改系统提示词、头像、名称和思考强度（low），此时 Node 尚未启动。随后首次提问，工作使用配置版本 2，返回了仅在新版提示词中指定的虚构代号。主机耗时 2.085 秒，最终助手消息报告输入 67、输出 88、总计 155 个 token，缓存读写均为 0。设置 5 秒空闲回收后确认 Node 已退出。此项验证新提示词和统计字段，未独立验证供应商内部采用的推理强度。

两次查表均以冷执行进程开始，每约 200 毫秒读取 Rust 与 Node 的 `/proc/<pid>/smaps_rollup`，相加后取最大采样值，空闲后检查 Node 退出、会话数归零。8,276 token 测试共 83 次采样，最高 77.74 MiB，空闲 8.03 MiB。33,108 token 测试共 97 次采样，最高 79.29 MiB，空闲 7.95 MiB。采样不包含模拟器、命令行和远端推理服务。同机另有独立的长期测试进程，共享页分摊会影响结果。每种负载只测一次，不能推算峰值上限、长期内存增长、真机网络体验或模型计费。
