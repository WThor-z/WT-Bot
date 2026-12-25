# WT-Bot 文档

第一次用 WT-Bot，请先看[下载与配对](../README.md)。电脑已经连上，但手机里没有可选的模型？看[模型设置](models.md)。

## 想改代码，从哪里开始？

- **改手机界面**。先[构建 Android 调试版](../android/README.md)，用本地会话试手势和输入法。[会话状态](android.md)解释了切换聊天和临时跳转的区别。
- **改模型或回复流程**。先[跑通一次离线对话](../runtime/README.md#构建和启动)，再看[消息从手机到模型的过程](runtime.md)。接入自己的服务时，参照 [Pi 配置示例](runtime/pi-model.md)。
- **改桌面窗口**。[Windows](../runtime/windows/README.md#从-linux-构建) 和 [Linux](../runtime/desktop/README.md#从源码构建) 分别构建，两端共用 Rust 服务。
- **讨论新功能**。先看[路线图](roadmap.md)区分现状和计划，再看[产品方向](product.md)和[记忆与成长](bot-growth.md)。

## 按问题查实现

| 遇到的问题 | 先看哪里 |
| --- | --- |
| 手机断网前发出的消息还会再发一次吗？ | [发送与重连](runtime/mobile.md#消息的生命周期) · [收件去重](runtime/storage.md#接收事务) |
| 谁能创建 Bot？两台手机同时改了怎么办？ | [管理权限、版本冲突与头像](runtime/bots.md) |
| 在家能聊，出门后连不上 | [选连接方式](runtime/remote-access.md) · [中继部署](runtime/relay.md) · [中继协议](runtime/remote-protocol.md) |
| 收到提交号后没有正文 | [Rust 与 Node 的通信](runtime/ipc.md) · [Pi 执行记录](pi-durable-engine.md) |
| 服务重启后怎么找回回复？ | [两份数据库之间的恢复](runtime/storage.md#两份存储之间的恢复) · [Pi Durable API](pi-durable.md) |
| 空闲时为什么还有进程？ | [进程调度](runtime/supervisor.md) · [资源上限和测量](runtime-resources.md) |

修改接口前核对 [业务库](runtime/host.sql)、[设备库](runtime/mobile.sql)、[IPC 类型](runtime/ipc-v1.ts)。提交前按[贡献指南](../AGENTS.md)运行对应测试。
