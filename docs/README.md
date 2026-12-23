# WT-Bot 开发文档

[项目首页](../README.md) · [贡献指南](../AGENTS.md) · [Android 构建与测试](../android/README.md)

WT-Bot 由手机上的聊天客户端和个人电脑上的 Runtime 组成。Android 可以独立运行，也可以通过 TLS 配对 [Linux 桌面服务](../runtime/README.md)，同步各个 Bot 的文字私聊。桌面端采用 **Rust + TypeScript**。下表中的架构文档也包含后续的设备、工具和后台任务设计。

## 按开发任务查阅

| 要解决的问题 | 文档 |
| --- | --- |
| 当前版本做到了什么？下一个阶段优先做什么，怎样验收？ | [产品路线图](roadmap.md) |
| 新功能值得做吗？Bot、私聊、话题和记忆各自承担什么？ | [产品方向与设计取舍](product.md) |
| 用户定下初始性格后，Bot 如何从经历中形成自己的判断？怎样验证它在成长？ | [产品设计 · Bot 的记忆与成长](bot-growth.md) |
| 切换会话、排队、停止、引用和迁移应保留哪些行为？ | [Android 交互与会话状态](android.md) |
| 怎样安装桌面版并取得配套 APK？ | [桌面启动与配对](../runtime/desktop/README.md) |
| 如何构建、启动、恢复桌面服务并测量内存？ | [Runtime 开发指南](../runtime/README.md) · [发布构建实测](runtime-resources.md#本机发布构建的短时测量) |
| 如何用本机 Pi 配置中的模型，验证多轮对话和重启恢复？ | [接入 Pi 模型与线上实测](runtime/pi-model.md) |
| 怎样配对电脑、撤销设备、处理发送中断和同步历史？ | [Android 配对与私聊同步](runtime/mobile.md) |
| 如何在手机上创建 Bot、更换头像、切换模型并处理并发编辑？ | [Bot 配置与管理权限](runtime/bots.md) · [图片头像](runtime/bots.md#图片头像) |
| 出门后怎么连接，断线后如何恢复？ | [自托管中继与设备升级](runtime/relay.md) · [网络配置](runtime/remote-access.md) · [中继协议](runtime/remote-protocol.md) |
| 手机发出一条消息后，由谁接收、执行、恢复和交付？ | [Runtime 架构](runtime.md) |
| Rust 如何保存私聊、执行会话和工作？如何与 Pi 对账？ | [数据模型与存储](runtime/storage.md) · [SQLite 表结构](runtime/host.sql) |
| Rust 和 TypeScript 如何传递命令、进度与结果？ | [IPC 协议](runtime/ipc.md) · [消息类型](runtime/ipc-v1.ts) |
| 何时启动、复用和回收进程？发生崩溃如何恢复？ | [进程管理与调度](runtime/supervisor.md) |
| 什么需要常驻？何时释放内存？长时间运行看哪些指标？ | [Runtime 资源管理](runtime-resources.md) |
| TypeScript 如何调用 Pi，保存提交、读取历史、暂停和恢复任务？ | [Pi Durable 接口指南](pi-durable.md) |
| 怎样跟踪一次模型调用、工具执行和最终答案的关系？ | [Pi Durable 执行引擎](pi-durable-engine.md) |

## 文档与实现的关系

产品、Android 和 Runtime 文档约定 WT-Bot 对用户和各模块提供的行为。两份 Pi 文档按上游 v1.10.0 编写，其中的代码和执行记录用于说明该版库的语义。升级依赖时，重点复查接收去重、停止范围、任务唤醒、存储兼容性和订阅释放。

修改模块边界或用户可见行为时，同步更新对应文档。记录性能数据时写明构建、负载、采样范围和时间。历史测量、拟定预算和正式版本的运行结果分开记录。
