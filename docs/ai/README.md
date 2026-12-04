# 青竹 BLE SDK · AI 知识库

> 这个文件夹是写给 **AI** 看的 SDK 说明。任何 AI / 工程师想快速、准确地了解这套 SDK，从这里开始即可，不必先通读源码。
> 所有 API 签名、默认值、状态枚举均已与源码逐一核对（核对日期 2026-11-26，对应版本 v1.0.0-preview.2）。

## 文件清单（建议按顺序读）

| 文件 | 内容 | 适合谁 |
|---|---|---|
| [01-概览.md](01-概览.md) | 定位、解决什么问题、适用场景、模块组成、版本与诚实边界 | 所有人 |
| [02-API参考.md](02-API参考.md) | 门面 / 任务 / 命令 / 扫描全部公开 API、默认值、代码示例 | 接入与业务开发 |
| [03-架构与机制.md](03-架构与机制.md) | 四层架构、六大核心机制、设计取舍、源码索引 | 架构研究、排错、二次开发 |
| [04-协议插件开发.md](04-协议插件开发.md) | ProtocolPlugin 全部方法、默认连接流程、心跳 / stableId / 扫描下沉、完整示例 | 接入新设备协议 |

## 30 秒版本

- **是什么**：以任务为中心的 Android BLE SDK。一台设备 = 一个任务，内核托管「扫描寻人 → 排队 → 连接 → 发送 → 重试 → 收尾」全流程；新设备类型通过协议插件接入，不改内核。
- **一句话前提**：BLE 资源在一个进程里是共享的，必须有明确的所有者；否则任何调度策略都无法生效。
- **最小用法**：

```java
QingzhuSdk.init(context);                          // Application.onCreate，幂等
QingzhuSdk.startScan(listener);                    // 可选：UI 设备列表
QTask task = QingzhuSdk.createTask(mac);           // 万物皆任务
task.send(QCommand.builder().send("{\"action\":\"echo\"}").build(),
          result -> { /* result.isSuccess() / payload() / stage() / error() */ });
```

## 要看源码时的推荐顺序

1. `qingzhu-company-sdk/src/main/java/com/qingzhu/sdk/QingzhuSdk.java` — 门面全部公开方法
2. `qingzhu-core/src/main/java/com/qingzhu/ble/sdk/core/api/` — QTask / QCommand / TaskResult / TaskStage / TaskState / TaskOutcome / TaskSnapshot / ScanOptions / Subscription
3. `qingzhu-core/src/main/java/com/qingzhu/ble/sdk/core/protocol/ProtocolPlugin.java` — 协议契约（每个 default 方法都有设计注释）
4. `qingzhu-core/src/main/java/com/qingzhu/ble/sdk/core/` — QSdk（内核入口）、kernel/QTaskPool、pool/ConnectionPool、scan/ScanEngine、protocol/ActionRouter
5. 协议参考实现：`qingzhu-protocol-generic/`、`qingzhu-protocol-eddystone/`
6. 真实调用示例：`qingzhu-demo-main/src/main/java/com/qingzhu/demo/sdk/SdkManager.kt`

## 给 AI 的约束

- 不要凭 BLE 常识猜测本 SDK 行为，以本文档与源码为准；
- 修改公开 API 前先读 02 的「默认值」与「状态模型」：**恰好一次回调、BUSY 拒收、没有 FAILED 态**这三处最容易被误判；
- 接入私有协议时不要猜协议：需要协议文档 / 帧格式 / 抓包数据，做法见 04。
