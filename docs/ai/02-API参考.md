# 02 · API 参考

> 全部签名与默认值按源码核对（2026-11-26，v1.0.0-preview.2）。门面类是 `com.qingzhu.sdk.QingzhuSdk`（`qingzhu-company-sdk` 模块），其余 API 在 `qingzhu-core` 的 `com.qingzhu.ble.sdk.core` 包下。回调均在**主线程**。

## 接入三件事

**1. 依赖（源码模块）**

```groovy
// settings.gradle
include ':qingzhu-core'
include ':qingzhu-company-sdk'
include ':qingzhu-protocol-generic'
include ':qingzhu-protocol-eddystone'

// app/build.gradle
dependencies {
    implementation project(':qingzhu-company-sdk')   // api 传递 core 与两个示例协议
}
```

**2. 权限**

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
```

Android 12+ 动态申请 `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`；Android 11 及以下需定位权限并打开系统定位。

**3. 初始化**（`Application.onCreate`，幂等；自动注册 Eddystone 0xFEAA 与 Generic 0xFFE0 两个开源协议）

```java
QingzhuSdk.init(context);
```

## QingzhuSdk（门面，全静态方法）

### 扫描

| 方法 | 说明 |
|---|---|
| `startScan(QSdk.ScanListener)` | 确保扫描开启并订阅结果；快照按 stableId 去重，**每秒批量回调** |
| `startScan(ScanOptions, QSdk.ScanListener)` | 带时长与过滤条件的 UI 扫描 |
| `stopScan()` | 退订 UI 回调并真正停止底层扫描 |
| `restartScan()` | 权限授予后 / 手动重扫 |
| `setScanStateListener(QSdk.ScanStateListener)` | 扫描中 / 已停止变化回调 |

`ScanListener` 三个回调：`onDevices(List<QDevice>)`（每秒批量）、`onScanFailed(int errorCode, String message)`（权限 / 蓝牙关闭 / 系统失败）、`onScanStopped(List<QDevice>)`（定时结束时的最终快照）。

**ScanOptions（只影响 UI 回调，不影响任务池寻人）**

```java
QingzhuSdk.startScan(
        ScanOptions.builder()
                .setTimeoutMs(30_000)        // 到点自动停止；0 = 持续扫描（默认）
                .setMinRssi(-80)             // 低于此信号不过滤进来
                .setNamePrefix("ESL")        // 名称前缀，大小写不敏感
                .addProtocol("generic")      // 只保留指定协议（ProtocolType 或 id 字符串）
                .addStableId("A1B2C3D4E5F6") // 只保留指定稳定身份（不是 MAC）
                .build(),
        listener);
```

约束：`timeoutMs > 0` 时最小 1000ms；过滤器在 `build()` 后不可变。**过滤只作用于 UI 回调，任务池仍能看到完整广播**——寻人与重寻址不受过滤影响。

### 任务

| 方法 | 说明 |
|---|---|
| `createTask(String mac)` / `createTask(QDevice device)` | 创建任务；**该设备已有任务则先删除旧任务再新建** |
| `getTask(String mac)` | 只查询，不创建；没有返回 `null` |
| `deleteTask(String mac)` | 删除任务（取消当前操作、断开、移出任务池）；不存在则忽略 |
| `observeAll(Object owner, QSdk.TaskListListener)` | 观察所有任务；注册后**立即推送一次**当前快照，之后每次变化回调不可变 `List<TaskSnapshot>`；返回 `Subscription` |
| `snapshots()` | 当前所有任务的不可变快照（拉取式） |

`createTask` 与 `getTask` 的选择：多页面共享同一台设备用 `getTask`（没有再 `createTask`）；直接 `createTask` 会**静默替换**旧任务并断开其连接，旧任务之后的调用全部失败。

### 调度旋钮（全局）

| 方法 | 默认 | 说明 |
|---|---|---|
| `setMaxConnections(int n)` | 0 | 同时连接数；**0 = 按设备建议值（初始化时取一次，不自动学习）**，1-N = 手动固定 |
| `setMaxTransfers(int n)` | 1 | 同时传输数；1 = 串行传输（推荐起点） |
| `setMaxRetries(int n)` | 3 | 连接失败 / 发送失败 / 寻人超时各算一次重试 |
| `setMaxPendingIntents(int n)` | 10_000 | 每台设备待执行命令上限；**0 = 忙碌时直接失败（`BUSY`），不排队** |
| `setConnectCallbackTimeoutMs(long ms)` | 20_000（最小 5_000） | 系统 `connectGatt` 回调兜底超时 |
| `setCommandTimeoutMs(long ms)` | 8_000；0 = 不启用 | 单条 SEND 命令应答超时；**CONNECT 与 noAck 命令不启用** |
| `getConcurrency()` | - | 当前连接并发容量（自动模式下为内核建议值） |

### 配置

| 方法 | 说明 |
|---|---|
| `settings()` | 全局设置中心 `BleSettings`：内核通用开关 + 已注册协议声明的专属项；不配置的项用默认值；`listAll()` 列出全部 key 与说明 |
| `registerProtocol(ProtocolPlugin)` | 注册协议插件；重复注册同一协议幂等 |
| `getProtocols()` | 已注册协议 id 列表 |

## QTask（任务句柄）

```java
public interface QTask {
    String id();                // 任务唯一 ID
    String deviceMac();         // 目标设备 mac
    String currentMac();        // 当前实际操作的 mac（重寻址后可能更新）
    QDevice getDevice();        // 找到的设备；未找到为 null

    TaskState getState();       // 当前状态（派生值，供展示）
    TaskOutcome getOutcome();   // 最近一次命令的终态分类
    String getResult();         // 最近一次成功命令的回显；没有为 null
    String getError();          // 最近一次失败原因；没有为 null
    int getProgress();          // 发送进度 0-100
    int getSentBytes();         // 已发送字节（非发送中为 0）
    int getTotalBytes();        // 本次传输总字节（非发送中为 0）
    int pendingIntentCount();   // 等待当前操作结束的命令数
    boolean isDeleted();

    void send(QCommand command, TaskCallback callback);  // 结果确定后回调恰好一次
    void connect(TaskCallback callback);                 // 等同 send(connect().build())
    void disconnect();                                   // 断开，任务保留
    void setConnectParams(Map<String, Object> params);   // 连接参数，对之后的连接生效
    Subscription observe(Object owner, TaskObserver observer); // owner 销毁自动取消
    void cancel();              // 取消当前操作，回到操作开始前的链路状态
    void delete();              // 取消 + 断开 + 移出任务池
}
```

### cancel / disconnect / delete 三种语义

| | `cancel()` | `disconnect()` | `delete()` |
|---|---|---|---|
| 停止当前操作 | 是 | 是 | 是 |
| 之后的链路 | 回到操作开始前的状态 | 断开 | 断开 |
| 任务留在池里 | 是 | 是 | 否 |
| 命令回调的 `stage` | `CANCEL` | `CANCEL` | `DELETE` |
| 之后再调用 | 任务可继续使用 | 任务可继续使用 | 所有调用返回失败（`CLOSED`） |

`cancel()` 回退规则：操作开始前已连接且正在发送 → 只中止发送、保持连接；其余情形（寻人、排队、建连、重试等待，或开始前未连接）→ 断开回到未连接。

### 连接参数

`setConnectParams(Map)` 是**任务级**信息（这台设备怎么连），不属于命令；内核只承载不翻译，由协议插件在 `beforeConnect` / `onGattReady` 里解释。

## QCommand（命令）

```java
QCommand.builder().connect().build();                            // 连接并保持
QCommand.builder().send(json).build();                           // 发 JSON（发完按任务期望收尾）
QCommand.builder().send(json, bytes).build();                    // JSON + 单块字节（固件等）
QCommand.builder().send(json, attachments).build();              // JSON + 多附件 Map<String, byte[]>
QCommand.builder().send(json).keepConnected().build();           // 发完保持连接
QCommand.builder().send(json).disconnectAfter().build();         // 发完必须断开
QCommand.builder().send(json).noAck().build();                   // 不要求从机应答（见下方注意）
QCommand.builder().connect().reconnect(policy).build();          // 意外断开自动重连
QCommand.builder().send(json).timeout(15_000).build();           // 覆盖单条命令应答超时
```

Builder 规则（`build()` 时校验）：

- 不指定 `connect()` / `send(...)` → `IllegalStateException`；
- `keepConnected()` 与 `disconnectAfter()` **互斥**，同时调用 → `IllegalStateException`；
- `timeout(ms)`：`-1` = 用 SDK 默认（`USE_DEFAULT_TIMEOUT_MS`），`0` = 该条不启用，`>0` = 覆盖默认；小于 -1 → `IllegalArgumentException`；
- `reconnect` 默认 `ReconnectPolicy.OFF`，**不是默认无限重连**。

> 注意：`noAck()` 目前只是命令上的标记，还没有传给底层，暂不起作用。

发完是否断开的默认行为：任务经 `connect` 连接过 → 发完保持连接；否则发完断开。`disconnectAfter()` 显式优先于这个期望（适合「发完必须断开设备才生效」的设备）。

## ReconnectPolicy（自动重连策略）

```java
ReconnectPolicy.OFF                                  // 默认：意外断开只通知，不自动重连
ReconnectPolicy.of(3, 3000)                          // 固定间隔：每 3 秒，最多 3 次
ReconnectPolicy.withBackoff(3, 3000, 2f)             // 指数退避：3s → 6s → 12s
ReconnectPolicy.forever(3000)                        // 无限重连（固定间隔）
ReconnectPolicy.foreverWithBackoff(3000, 2f)         // 无限重连 + 指数退避（两参，注意签名）
```

- 只在**意外断开**时生效，用户主动 `disconnect()` / `cancel()` 不触发；
- 复用连接池的「新鲜地址闸门」：设备重新广播被扫到才真正发起 GATT 连接；
- 重连成功后重置计数并再次回调 `onConnected`；全部耗尽才 `onFailed`；
- 退避间隔封顶 60 秒（`MAX_BACKOFF_MS`）；`isForever()` 判断无限模式。

## 状态模型

### TaskState（任务现在在做什么）

| 状态 | 含义 |
|---|---|
| `UNKNOWN` | 只有 MAC，还没找到设备 |
| `READY` | 已找到设备，空闲、未连接 |
| `SEARCHING` | 占位任务正在扫描寻人 |
| `QUEUED` | 等连接窗口 / 传输窗口，或处在重试等待 |
| `CONNECTING` | 正在建立 GATT 连接 |
| `CONNECTED` | 已连接，空闲或保持连接 |
| `SENDING` | 正在发数据，看 `progress / sentBytes / totalBytes` |

**没有 `FAILED` 状态**：失败后任务回到 `READY` 或 `UNKNOWN`，失败分类与原因放在 `outcome / error` 里。

### TaskStage + TaskResult（单条命令结果）

`task.send(command, callback)` 的回调恰好一次（成功、失败、取消、删除、超时、拒收全部收口；被拒绝也回调一次），回调在主线程。

| `isSuccess()` | `stage()` | 含义 |
|---|---|---|
| `true` | - | 成功；`payload()` 是设备回显，可能为 null |
| `false` | `SEARCH` / `CONNECT` | 寻人或连接阶段失败，重试耗尽 |
| `false` | `SEND` | 已连接后发送或业务失败，重试耗尽 |
| `false` | `CANCEL` | 被 `cancel()` / `disconnect()` 取消，或前序命令失败导致取消 |
| `false` | `DELETE` | 任务被删除 |
| `false` | `BUSY` | 待办队列已满，命令**没有被接受** |
| `false` | `CLOSED` | 任务已删除，不能再接收命令 |

### TaskOutcome（快照上的终态分类）

`SUCCEEDED` / `CONNECT_FAILED` / `OPERATION_FAILED` / `CANCELLED`。

看快照判断 UI 语义：

| UI 语义 | 判断条件 |
|---|---|
| 正在执行 | `state` ∈ {SEARCHING, QUEUED, CONNECTING, SENDING} |
| 有排队命令 | `pendingCount() > 0` |
| 成功 | `outcome == SUCCEEDED` 且 `error == null` |
| 连接阶段失败 | `outcome == CONNECT_FAILED` |
| 发送或业务失败 | `outcome == OPERATION_FAILED` |
| 取消或删除 | `outcome == CANCELLED` |

> **关键**：`result != null` 不等于成功。成功失败的权威字段是 `TaskOutcome`，`state` 只说明当前阶段。

### TaskSnapshot（不可变快照）

`id() / deviceMac() / currentMac() / state() / outcome() / progress() / sentBytes() / totalBytes() / result() / error() / pendingCount()`——`observeAll` / `observe` 回调的就是它。

## QDevice（扫描设备模型）

| 方法 | 说明 |
|---|---|
| `getMac()` | 当前广播 MAC（轮换地址设备会变） |
| `getStableId()` | **稳定身份**：16 位大写字母+数字（身份证风格），SDK 统一分配；协议未声明 `identityKey()` 时退回 mac。UI 去重 / 分组用它，别用 MAC |
| `getName()` / `getRssi()` | 名称与信号（扫描持续更新） |
| `getLastSeenAt()` | 最近被扫到的墙钟毫秒；从未为 0 |
| `isInRange(thresholdMs)` | 新鲜度判定：只置灰、不删除，是否移出列表由调用方决定 |
| `getProtocolType()` | 归属协议（第一个认领广播的插件） |
| `getMetadata(key)` / `getAllMetadata()` | 协议解析出的私有字段（固件版本、电量、deviceMac 等） |
| `matchesIdentity(identity)` | 协议无关的身份比对：归一化（去冒号/连字符、转大写）后依次比 bleMac → stableId → 各 metadata 值。后端给「无冒号小写」也能匹配 |

## 命令排队规则

同一台设备同一时刻只发一条命令，后续命令进该任务的 FIFO 待办队列，不会覆盖当前命令。

| 当前状态 | 新命令 | 行为 |
|---|---|---|
| 已连接 | `connect` | 立即回调成功，不重复建连 |
| 正在发送 | `connect` | 立即回调成功，发送完成后保持连接 |
| 正在连接 | `connect` | 合并，连接结果出来时一并回调 |
| 正在发送 | `send` | 进入待办队列 |
| 待办已满 | `send` | 回调 `TaskStage.BUSY`（命令未被接受） |
| 任务已删除 | 任意 | 回调 `TaskStage.CLOSED` |

队列的入队 / 容量判断是原子的，满时不会被静默丢弃。

## 典型代码

**五步发第一条指令**

```java
QingzhuSdk.init(this);                                        // 1. 初始化
QingzhuSdk.startScan(new QSdk.ScanListener() { ... });        // 2. 扫描（可选）
QTask task = QingzhuSdk.createTask(mac);                      // 3. 创建任务
task.setConnectParams(params);                                // 4. 可选：连接参数
task.send(QCommand.builder()                                  // 5. 发送
        .send("{\"action\":\"echo\"}")
        .disconnectAfter()
        .build(),
        result -> {
            if (result.isSuccess()) {
                String echo = result.payload();               // 可能为 null
            } else {
                TaskStage stage = result.stage();             // 失败阶段
                String error = result.error();
            }
        });
```

**批量配置（每台设备一个任务，业务自己统计）**

```java
AtomicInteger remaining = new AtomicInteger(macs.size());
AtomicInteger failed = new AtomicInteger();

for (String mac : macs) {
    QTask task = QingzhuSdk.getTask(mac);          // 复用，避免 createTask 静默替换
    if (task == null) task = QingzhuSdk.createTask(mac);
    task.send(configCommand, result -> {
        if (!result.isSuccess()) failed.incrementAndGet();
        if (remaining.decrementAndGet() == 0) showSummary(macs.size(), failed.get());
    });
}
```

**网关场景（云端指令 → 多设备转发）**

```java
public void dispatch(CloudCommand cmd) {
    QTask task = QingzhuSdk.getTask(cmd.mac);
    if (task == null) task = QingzhuSdk.createTask(cmd.mac);

    task.send(QCommand.builder().send(cmd.payload).keepConnected().build(), result -> {
        if (result.isSuccess()) {
            cloud.ack(cmd.id, result.payload());
        } else if (result.stage() == TaskStage.BUSY) {
            cloud.requeue(cmd.id);                 // 队列满，未被接受
        } else {
            cloud.fail(cmd.id, result.stage(), result.error());
        }
    });
}
```

队列在内存中：进程重启后丢失，云端需保留未确认指令并重新投递（建议带业务 `cmd.id` 做幂等去重）。

## 易错点清单（AI 与新人最常踩）

1. **`createTask` 会替换旧任务**：旧任务连接被断开、句柄失效；要复用先 `getTask`。
2. **`stopScan()` 会停掉底层扫描**：`SEARCHING` 中的任务不会重新拉起扫描，只能等 30 秒超时后重试；尽量在任务结束后再关扫描。
3. **扫描不会自动停止**：任务 `send` 会自动开扫描寻人（默认 `ble.scanTimeoutSec = 0` 持续扫），关的时机在业务手里。
4. **没有 FAILED 状态**：失败看 `outcome / stage / error`，别找 `state == FAILED`。
5. **`result != null` 不等于成功**：看 `isSuccess()` / `TaskOutcome`。
6. **回调恰好一次**：包括 `BUSY` / `CLOSED` 拒收也会回调一次，不会「没消息就是没失败」。
7. **`setMaxConnections(0)` 不做运行时学习**：初始化取一次建议值后固定。
8. **`noAck()` 暂不生效**；`timeout` 只对一问一答的 SEND 生效，CONNECT / noAck 命令不启用。
9. **连接参数在任务上**（`setConnectParams`），不能放进 `QCommand`。
