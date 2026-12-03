// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Qingzhu BLE SDK contributors

package com.qingzhu.ble.sdk.core.pool;

import com.qingzhu.ble.sdk.core.common.QLog;
import com.qingzhu.ble.sdk.core.connect.ConnectListener;
import com.qingzhu.ble.sdk.core.connect.ConnectionEngine;
import com.qingzhu.ble.sdk.core.connect.GattClient;
import com.qingzhu.ble.sdk.core.connect.SessionKeys;
import com.qingzhu.ble.sdk.core.device.QDevice;
import com.qingzhu.ble.sdk.core.protocol.ProtocolPlugin;
import com.qingzhu.ble.sdk.core.protocol.ProtocolRegistry;
import com.qingzhu.ble.sdk.core.protocol.ProtocolType;
import com.qingzhu.ble.sdk.core.session.Session;
import com.qingzhu.ble.sdk.core.session.SessionRegistry;
import com.qingzhu.ble.sdk.core.settings.AddressFreshnessPolicy;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;

/**
 * 连接槎位调度器，语义对齐 ThreadPoolExecutor：core/max 决定同时能有几个连接活跃，
 * queue 决定超出时排多久，rejectionPolicy 决定队列也满了怎么处理。
 *
 * 默认池的队列是<b>无界</b>（{@link #QUEUE_UNBOUNDED}）：超出并发容量的连接请求不会失败，
 * 全部按 FIFO 排队，槽位释放后依次补位。适合「一次下发几百台设备」的场景，
 * 代价是排队期间没有超时——前面的请求等多久，后面的就跟着等多久。
 *
 * 单连接是这个模型的退化配置：new ConnectionPool(1, 1, 0, IMMEDIATE_FAIL)
 *（《新SDK架构-技术实现方案.md》第12.4节）。
 *
 * 同设备的连接请求管理——所有去重都按 stableId（设备身份）而不是 mac，
 * 因为同一台设备换址后的重复调用也必须被识别为"同一台"：
 * 1. 已连接 → 幂等返回成功（复用现有连接，绝不重复连接）；
 * 2. 连接进行中 → 合并回调，连接结果出来时所有调用方一起收到（只连一次，各回各的）；
 * 3. 释放中（GATT 正在异步断开）→ 排队，重复调用只保留最后一次；
 * 4. 无新鲜扫描数据 → 等设备重新广播被扫到再连；
 * 5. 池满 → 全局等待队列，槎位释放后按 FIFO 补位（同设备同样去重）。
 */
public final class ConnectionPool {

    private static final String TAG = "ConnectionPool";

    private final int corePoolSize;
    /**
     * 并发容量：同时允许多少个连接活跃。
     *
     * <p><b>本字段是"同时连接几台"的唯一权威。</b> 上层（自适应模块算出的建议值、门面 API）
     * 都只是往这里写，池子是最终执行者与裁判——这样"生效值"只有一份，不会出现
     * 上层以为设了 3、底层却按 7 跑的情况。
     */
    private volatile int maxPoolSize;
    /** 被强制的并发容量（0 = 未强制）：>0 时覆盖 maxPoolSize，并拒绝外部调整（SDK 策略） */
    private volatile int forcedCapacity = 0;
    private final BlockingQueue<ConnectRequest> waitingQueue;
    private final ConcurrentHashMap<String, Session> activeSessions = new ConcurrentHashMap<>();
    /**
     * 底层 GATT 正在异步断开的设备（按 stableId 记，断开完成前不接受该设备的新连接，请求排队）。
     * 用 stableId 而不是 mac：同一台设备换址后的重复调用也必须被去重。
     */
    private final java.util.Set<String> releasingStableIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 释放期间排队的连接请求（stableId -> 最新一次请求，重复点击覆盖旧的） */
    private final ConcurrentHashMap<String, ConnectRequest> pendingByStableId = new ConcurrentHashMap<>();
    /** 等待设备重新被扫到的连接请求（stableId -> 最新一次请求） */
    private final ConcurrentHashMap<String, ConnectRequest> waitingScanByStableId = new ConcurrentHashMap<>();
    /** 连接进行中的设备：stableId -> 当前连接实际使用的 mac */
    private final ConcurrentHashMap<String, String> activeMacByStableId = new ConcurrentHashMap<>();
    /** 已连接完成的设备（stableId 集合）：再次调用 connect 时幂等返回成功，不重复连接 */
    private final java.util.Set<String> connectedStableIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 设备当前的连接请求，从排队、等待广播到建连和重试均需要核对请求身份。 */
    private final ConcurrentHashMap<String, ConnectRequest> activeRequestByStableId = new ConcurrentHashMap<>();
    private final Object requestLock = new Object();
    /** 自动重连策略登记（stableId -> policy）：意外断开时读取；用户主动断开时移除（取消未发起的重连） */
    private final ConcurrentHashMap<String, ReconnectPolicy> policyByStableId = new ConcurrentHashMap<>();
    /** mac -> stableId 反查（意外断开后 session 已清，用户主动 release(mac) 时仍要能撤销重连登记） */
    private final ConcurrentHashMap<String, String> stableIdByMac = new ConcurrentHashMap<>();
    /**
     * 连接进行中合并进来的回调（stableId -> 等待同一连接结果的调用方列表）：
     * 连接成功/失败时，所有合并的调用方与首个调用方收到同一个结果——只连一次，各回各的。
     */
    private final ConcurrentHashMap<String, java.util.List<PoolConnectListener>> mergedListenersByStableId = new ConcurrentHashMap<>();
    /** 等设备重新广播的最长时间：超时则判定设备不在广播范围内 */
    private static final long WAIT_SCAN_TIMEOUT_MS = 30_000;
    /** 连接流程整轮尝试的默认总次数（首次 + 重试）：失败后从头重试 1 次 */
    private static final int DEFAULT_MAX_CONNECT_ATTEMPTS = 2;
    private final RejectionPolicy rejectionPolicy;
    private final ConnectionEngine connectionEngine = new ConnectionEngine();
    /** 建连窗口让路动作（平台适配层注入；未注入 = 建连期间不干预扫描） */
    private volatile Runnable scanSuspendAction;
    private volatile Runnable scanResumeAction;

    // ---- 建连忙闲窗口（扫描让路的批量合并） ----
    // 旧机制按「每台建连」停扫/恢复：批量串行建连时每台一对 stopScan+startScan，
    // 30s 内超过系统 5 次限流阈值（Android 7+），扫描被静默拒绝——注册成功但永不投递，
    // 看门狗要 30s+ 才能救回，期间批量流程「轮询扫描缓存」拿不到任何广播。
    // 新机制按「连接池忙闲」合并：忙（有等待/在途的建连请求）= 停扫一次并撑住；
    // 闲满宽限期（没有新请求跟上）= 恢复一次。批量 N 台从 N 对开关压到 1 对，
    // 中途追加任务只要在宽限期内跟上，窗口自动延长——不需要上层的「批量」语义。
    /** 建连闸门内的在途请求计数（acquireSlot 任务起止配对增减） */
    private final java.util.concurrent.atomic.AtomicInteger gateInFlight =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 扫描让路窗口状态与宽限定时器（gate 线程 / 调用方线程 / settle 线程都会进来） */
    private final Object scanGateLock = new Object();
    private boolean scanSuspendedByPool = false;
    private java.util.concurrent.ScheduledFuture<?> scanResumeFuture = null;
    /** 闲下多久才恢复扫描：吸收「上一台刚终态、下一台马上进来」的空档与中途追加任务 */
    private static final long SCAN_RESUME_GRACE_MS = 3_000;

    /**
     * 释放完成后的"从机复位等待"：主机侧 GATT 关闭 ≠ 从机已复位。断开后立刻重连，
     * 从机协议状态机可能还停在上一轮会话（表现为 GATT 能连、认证帧无应答、8s 超时）。
     * 释放完成后再等这一小段时间才执行（排队的/新来的）连接，期间新请求照常排队。
     */
    private static final long RELEASE_SETTLE_MS = 1000;
    /** 可配置的从机复位等待（ble.releaseSettleMs）：批量短连接场景每台都等 1s 太奢侈 */
    private static long releaseSettleMs() {
        try {
            long v = com.qingzhu.ble.sdk.core.settings.BleSettings.get()
                    .getLong("ble.releaseSettleMs");
            return v > 0 ? v : RELEASE_SETTLE_MS;
        } catch (Throwable t) {
            return RELEASE_SETTLE_MS;
        }
    }
    /** 连接失败后的退避：1 轮 2 秒、2 轮 4 秒、3 轮以上最多 6 秒，避免连续踩同一个不可连接窗口 */
    private static final long RETRY_BASE_DELAY_MS = 2_000L;
    private static final long RETRY_MAX_DELAY_MS = 6_000L;
    private final java.util.concurrent.ScheduledExecutorService settleScheduler =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "qingzhu-release-settle");
                t.setDaemon(true);
                return t;
            });

    /**
     * 建连线程池按许可数推进 connectGatt、服务发现和协议初始化。默认串行建连，
     * 已连接设备可继续并行传输。maxPoolSize 单独限制同时保有的连接数。
     */
    private final java.util.concurrent.ExecutorService connectGate =
            java.util.concurrent.Executors.newFixedThreadPool(MAX_CONNECT_CONCURRENCY, r -> {
                Thread t = new Thread(r, "qingzhu-connect-gate");
                t.setDaemon(true);
                return t;
            });
    /** 建连并发上限（线程池容量）；实际并发由 connectConcurrency 经信号量控制 */
    private static final int MAX_CONNECT_CONCURRENCY = 4;
    /** 实际允许的并发建连数（默认 1 = 串行；批量场景可调到 2~3 提速） */
    private volatile int connectConcurrency = 1;
    /** 并发建连许可：doAcquireSlot 进入时取、建连终态放行时释放 */
    private final ConnectPermits connectPermits = new ConnectPermits();

    private static final class ConnectPermits extends Semaphore {
        private ConnectPermits() {
            super(1, true);
        }

        private void resize(int delta) {
            if (delta > 0) {
                release(delta);
            } else {
                // Permit debt drains as existing attempts finish, before new attempts may enter.
                reducePermits(-delta);
            }
        }
    }
    /**
     * 正在占用建连闸门的放行信号（mac -> latch）。
     * 建连途中被主动释放（页面退出 / 任务删除）时，连接流程不会再回调 onConnected/onFailed，
     * 如果不在这里放行，闸门会等到当前协议的整轮建连超时，
     * 期间所有设备的新连接全部排队。
     */
    private final ConcurrentHashMap<String, java.util.concurrent.CountDownLatch> gateLatchByMac =
            new ConcurrentHashMap<>();

    /**
     * 队列容量传这个值表示无界：超出并发容量的请求不会被拒绝，全部 FIFO 排队。
     */
    public static final int QUEUE_UNBOUNDED = -1;

    public ConnectionPool(int corePoolSize, int maxPoolSize, int queueCapacity, RejectionPolicy rejectionPolicy) {
        if (corePoolSize < 1 || maxPoolSize < corePoolSize) {
            throw new IllegalArgumentException("corePoolSize 必须 >= 1 且 maxPoolSize >= corePoolSize");
        }
        this.corePoolSize = corePoolSize;
        this.maxPoolSize = maxPoolSize;
        // QUEUE_UNBOUNDED：无界队列，请求永不丢弃（顺序下发几百台设备时用）
        // 其余情况：LinkedBlockingQueue 不支持容量 0，queueCapacity<=0 时退化为最小容量 1
        //（单连接 "不排队" 语义由 maxPoolSize 限制保证：池满即拒绝/挂起，几乎不会用到队列位）
        this.waitingQueue = queueCapacity == QUEUE_UNBOUNDED
                ? new LinkedBlockingQueue<>()
                : new LinkedBlockingQueue<>(Math.max(queueCapacity, 1));
        this.rejectionPolicy = rejectionPolicy;
    }

    /**
     * 默认配置：初始并发容量 7（对齐 Android GATT 常见上限，之后可由
     * {@link #setConcurrencyCapacity(int)} 按本机实际能力动态收放）、<b>无界队列</b>。
     *
     * 队列无界意味着：一次提交几百台设备的连接请求也不会被拒绝，全部排队等槽位，
     * 按 FIFO 依次建连。{@link RejectionPolicy} 在这种情况下不会被触发。
     */
    public static ConnectionPool defaultPool() {
        return new ConnectionPool(1, 7, QUEUE_UNBOUNDED, RejectionPolicy.IMMEDIATE_FAIL);
    }

    /** 现有系统等价配置：只允许 1 个连接，不排队，新请求直接拒绝 */
    public static ConnectionPool singleConnectionOnly() {
        return new ConnectionPool(1, 1, 0, RejectionPolicy.IMMEDIATE_FAIL);
    }

    /**
     * @param device 扫描阶段识别到的完整 QDevice（含 metadata，如协议自定义的 deviceMac）。
     *               会把 metadata 逐条复制进新建的 Session，供连接阶段（如重寻址）读取。
     */
    public void requestConnect(QDevice device, PoolConnectListener listener) {
        requestConnect(device, listener, ReconnectPolicy.OFF, null, null, DEFAULT_MAX_CONNECT_ATTEMPTS, true);
    }

    /**
     * 发起连接（带自动重连策略）：连接建立后若发生<b>意外断开</b>（从机掉电/走出范围等，
     * 用户主动断开不算），按策略自动重连——复用新鲜地址闸门，设备重新广播被扫到才真正重连；
     * 重连成功再次回调 onConnected；全部耗尽才回调 onFailed(CONNECTION_LOST)。
     */
    public void requestConnect(QDevice device, PoolConnectListener listener, ReconnectPolicy reconnectPolicy) {
        requestConnect(device, listener, reconnectPolicy, null, null, DEFAULT_MAX_CONNECT_ATTEMPTS, true);
    }

    /** 发起连接（带重连策略与协议参数） */
    public void requestConnect(QDevice device, PoolConnectListener listener,
                               ReconnectPolicy reconnectPolicy, com.qingzhu.ble.sdk.core.protocol.ProtocolParams params) {
        requestConnect(device, listener, reconnectPolicy, params, null, DEFAULT_MAX_CONNECT_ATTEMPTS, true);
    }

    /**
     * 发起连接（带重连策略、协议参数、连接整轮尝试次数）。
     * maxConnectAttempts = 连接流程的总尝试次数（首次 + 重试）：某一步失败后不原地重试，
     * 而是清理后从头再来一遍，直到尝试次数耗尽才回调 onFailed。默认 2（失败重试 1 次）。
     */
    public void requestConnect(QDevice device, PoolConnectListener listener,
                               ReconnectPolicy reconnectPolicy, com.qingzhu.ble.sdk.core.protocol.ProtocolParams params,
                               int maxConnectAttempts) {
        requestConnect(device, listener, reconnectPolicy, params, null, maxConnectAttempts);
    }

    /** 发起连接（带重连策略、协议参数、连接参数、连接整轮尝试次数） */
    public void requestConnect(QDevice device, PoolConnectListener listener,
                               ReconnectPolicy reconnectPolicy, com.qingzhu.ble.sdk.core.protocol.ProtocolParams params,
                               com.qingzhu.ble.sdk.core.connect.ConnectParams connectParams, int maxConnectAttempts) {
        requestConnect(device, listener, reconnectPolicy, params, connectParams, maxConnectAttempts, false);
    }

    /**
     * 发起连接（failFastWhenFull：池满时立即失败返回 {@code POOL_FULL_REJECTED} 还是进队列排队）。
     * 单个连接用 true（用户要「达到上限报错」），批量任务用 false（任务池自己控制并发、排队等槽位）。
     */
    public void requestConnect(QDevice device, PoolConnectListener listener,
                               ReconnectPolicy reconnectPolicy, com.qingzhu.ble.sdk.core.protocol.ProtocolParams params,
                               com.qingzhu.ble.sdk.core.connect.ConnectParams connectParams, int maxConnectAttempts,
                               boolean failFastWhenFull) {
        String mac = device.getMac();
        String stableId = device.getStableId();
        ProtocolType type = device.getProtocolType();
        QLog.d(TAG, "requestConnect mac=" + mac + " stableId=" + stableId + " protocol=" + type
                + " reconnect=" + reconnectPolicy
                + " active=" + activeSessions.size() + "/" + maxPoolSize);

        synchronized (requestLock) {
            // 状态 1：同一台设备（按 stableId 判定，换址后的重复调用也算同一台）已在连接中/已连接 → 幂等合并
            String activeMac = activeMacByStableId.get(stableId);
            if (activeMac != null) {
                Session session = activeSessions.get(activeMac);
                if (session != null) {
                    if (connectedStableIds.contains(stableId)) {
                        // 已连接：幂等返回成功（复用现有连接，不重复连接）
                        QLog.d(TAG, "设备已连接，幂等返回成功（不重复连接）stableId=" + stableId);
                        listener.onConnected(session);
                    } else {
                        // 连接进行中：合并回调——连接结果出来时所有调用方一起收到，只连一次
                        QLog.d(TAG, "设备连接进行中，合并到同一连接的回调 stableId=" + stableId);
                        mergedListenersByStableId
                                .computeIfAbsent(stableId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                                .add(listener);
                    }
                    return;
                }
            }
            // 状态 2：释放中 → 排队（同一设备重复点击只保留最后一次），GATT 完全关闭后自动连接
            if (releasingStableIds.contains(stableId)) {
                ConnectRequest request = new ConnectRequest(device, listener, reconnectPolicy, params, connectParams, maxConnectAttempts);
                trackRequest(request);
                pendingByStableId.put(stableId, request);
                QLog.d(TAG, "设备释放中，连接请求已排队 stableId=" + stableId + "（GATT 完全关闭后自动连接）");
                evaluateScanGate(); // 排队请求也是建连工作：撑住忙窗口
                return;
            }
            // 状态 3：池满 → 立即失败（failFast）或全局等待队列（同设备去重：保留最新请求）
            if (activeSessions.size() >= maxPoolSize) {
                if (failFastWhenFull) {
                    QLog.w(TAG, "连接池已满，立即失败 mac=" + mac + "（当前 " + activeSessions.size() + "/" + maxPoolSize + "）");
                    listener.onFailed(mac, com.qingzhu.ble.sdk.core.common.ErrorCode.POOL_FULL_REJECTED,
                            "已达到最大连接上限（" + activeSessions.size() + "/" + maxPoolSize + "）");
                    return;
                }
                QLog.w(TAG, "连接池已满，mac=" + mac + " 进入等待队列");
                ConnectRequest req = new ConnectRequest(device, listener, reconnectPolicy, params, connectParams, maxConnectAttempts);
                trackRequest(req);
                waitingQueue.removeIf(r -> r.getDevice().getStableId().equals(stableId));
                if (!waitingQueue.offer(req)) {
                    activeRequestByStableId.remove(stableId, req);
                    QLog.e(TAG, "等待队列也已满，直接拒绝 mac=" + mac);
                    rejectionPolicy.onRejected(req);
                }
                evaluateScanGate(); // 等待队列非空 = 忙：停扫窗口覆盖整个批量过程
                return;
            }
            // 统一入口：扫描缓存里有该设备的新鲜记录就直接连，没有则等设备重新被扫到再连
            ConnectRequest request = new ConnectRequest(device, listener, reconnectPolicy, params, connectParams, maxConnectAttempts);
            trackRequest(request);
            executeConnect(request);
        }
    }

    private void trackRequest(ConnectRequest request) {
        String stableId = request.getDevice().getStableId();
        activeRequestByStableId.put(stableId, request);
        stableIdByMac.put(request.getMac(), stableId);
    }

    private boolean isCurrentRequest(ConnectRequest request) {
        return activeRequestByStableId.get(request.getDevice().getStableId()) == request;
    }

    /**
     * 把请求交给建连闸门执行：同一时刻最多 {@link #connectConcurrency} 台在建连。
     *
     * <p>默认 1（串行）最稳——Android BLE 栈并发建连容易撞车（CCCD 写返回
     * GATT_INVALID_HANDLE、认证应答串台）。批量场景可调到 2~3 提速，需实机验证。
     */
    private void acquireSlot(ConnectRequest request, QDevice device) {
        connectGate.execute(() -> {
            try {
                connectPermits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                request.getListener().onFailed(device.getMac(),
                        com.qingzhu.ble.sdk.core.common.ErrorCode.INTERNAL_ERROR, "建连被中断");
                return;
            }
            gateInFlight.incrementAndGet();
            evaluateScanGate(); // 忙窗口开启：停扫一次（批量中后续建连共享这个窗口）
            try {
                doAcquireSlot(request, device);
            } finally {
                connectPermits.release();
                gateInFlight.decrementAndGet();
                evaluateScanGate(); // 在途归零且无排队 → 起宽限定时器，期满恢复扫描
            }
        });
    }

    /**
     * 并发建连数（1 = 串行，默认；2~4 = 并行提速）。
     * 增大立即生效；减小不阻塞调用线程，等正在建连的结束、许可自然收敛。
     */
    public void setConnectConcurrency(int n) {
        int target = Math.max(1, Math.min(MAX_CONNECT_CONCURRENCY, n));
        synchronized (this) {
            int current = connectConcurrency;
            if (target == current) {
                return;
            }
            connectPermits.resize(target - current);
            connectConcurrency = target;
            QLog.i(TAG, "并发建连数调整为 " + target + (target > current
                    ? "（放行 " + (target - current) + " 个许可）" : "（等待在途建连结束后收敛）"));
        }
    }

    /** 当前生效的并发建连数 */
    public int getConnectConcurrency() {
        return connectConcurrency;
    }

    private void doAcquireSlot(ConnectRequest request, QDevice device) {
        if (!isCurrentRequest(request)) {
            return;
        }
        PoolConnectListener listener = request.getListener();
        String mac = device.getMac();
        String stableId = device.getStableId();

        // 兜底闸门：万一有并发路径（等待扫描/队列补位）同时走到这里，同一台设备也只允许一个连接
        String existingMac = activeMacByStableId.get(stableId);
        if (existingMac != null && activeSessions.get(existingMac) != null) {
            Session active = activeSessions.get(existingMac);
            if (connectedStableIds.contains(stableId)) {
                QLog.d(TAG, "设备已连接，幂等返回成功（不重复连接）stableId=" + stableId);
                listener.onConnected(active);
            } else {
                QLog.d(TAG, "设备连接进行中，合并到同一连接的回调 stableId=" + stableId);
                mergedListenersByStableId
                        .computeIfAbsent(stableId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                        .add(listener);
            }
            return;
        }

        // 设备正在异步释放（上一条链路还没完全关闭）：这个请求是在释放前就排进闸门的，
        // 此刻不能直接开新链路（会和正在关闭的旧链路交叉，表现为刚连上就被关掉的“迟到链路”）。
        // 转入释放期间的排队表，GATT 完全关闭并等从机复位后自动执行；已有更新的请求则丢弃这个旧请求。
        if (releasingStableIds.contains(stableId)) {
            ConnectRequest existing = pendingByStableId.putIfAbsent(stableId, request);
            if (existing == null) {
                QLog.d(TAG, "设备释放中，闸门内的连接请求转入排队 stableId=" + stableId);
            } else if (existing != request) {
                // 释放期间已有更新的排队请求（取最后一次），这个旧请求被取代：必须回调失败，避免调用方悬挂
                QLog.d(TAG, "设备释放中，闸门内的旧连接请求被更新的排队请求取代 stableId=" + stableId);
                activeRequestByStableId.remove(stableId, request);
                listener.onFailed(mac, com.qingzhu.ble.sdk.core.common.ErrorCode.INTERNAL_ERROR,
                        "连接请求已被新的请求取代");
            }
            return;
        }

        ProtocolType type = device.getProtocolType();
        ProtocolPlugin plugin = ProtocolRegistry.get(type);
        if (plugin == null) {
            activeRequestByStableId.remove(stableId, request);
            QLog.e(TAG, "acquireSlot 失败：协议未注册 type=" + type
                    + "（请检查 App 启动时是否调用了 QingzhuBle.registerProtocol）");
            listener.onFailed(mac, com.qingzhu.ble.sdk.core.common.ErrorCode.PROTOCOL_NOT_FOUND, "协议未注册: " + type);
            return;
        }
        Session session;
        int copied;
        final java.util.concurrent.CountDownLatch established = new java.util.concurrent.CountDownLatch(1);
        synchronized (requestLock) {
            if (!isCurrentRequest(request)) {
                return;
            }
            // 多个建连线程可能同时抵达这里，容量检查和占用槽位需要在同一把锁内。
            if (activeSessions.size() >= maxPoolSize) {
                QLog.w(TAG, "闸门内二次检查：连接池已满，mac=" + mac + " 转入等待队列");
                waitingQueue.removeIf(r -> r.getDevice().getStableId().equals(stableId));
                if (!waitingQueue.offer(request)) {
                    activeRequestByStableId.remove(stableId, request);
                    rejectionPolicy.onRejected(request);
                }
                return;
            }
            session = SessionRegistry.getOrCreate(mac, type);
            copied = device.copyMetadataInto(session);
            if (request.getParams() != null) {
                request.getParams().copyInto(session);
            }
            if (request.getConnectParams() != null) {
                request.getConnectParams().copyInto(session);
            }
            session.put(SessionKeys.STABLE_ID, stableId);
            activeSessions.put(mac, session);
            activeMacByStableId.put(stableId, mac);
            stableIdByMac.put(mac, stableId);
            gateLatchByMac.put(mac, established);
        }
        java.util.List<com.qingzhu.ble.sdk.core.connect.ConnectStepSpec> steps = plugin.connectSteps();
        QLog.d(TAG, "acquireSlot 成功，开始跑连接流程 mac=" + mac
                + " 连接流程=" + (steps != null && !steps.isEmpty() ? "自定义" + steps.size() + "步" : "默认流程")
                + " 从Device复制了" + copied + "条metadata进Session");

        java.util.concurrent.atomic.AtomicBoolean roundFinished = new java.util.concurrent.atomic.AtomicBoolean();
        ConnectListener connectListener = new ConnectListener() {
            @Override
            public void onConnected(Session s) {
                synchronized (requestLock) {
                    if (!isCurrentRequest(request) || activeSessions.get(mac) != s) {
                        established.countDown();
                        return;
                    }
                    if (!roundFinished.compareAndSet(false, true)) {
                        return;
                    }
                    QLog.i(TAG, "连接成功 mac=" + mac);
                    connectedStableIds.add(stableId);
                    request.resetReconnectAttempts();
                    policyByStableId.put(stableId, request.getReconnectPolicy());
                    GattClient client = s.get(SessionKeys.GATT_CLIENT);
                    if (client != null) {
                        client.setUnexpectedCloseListener(() -> onUnexpectedDisconnect(stableId, mac));
                        // 等认证完成后再提优先级，避免连接参数更新与建连操作冲突。
                        client.requestHighPriorityDelayed();
                    }
                    com.qingzhu.ble.sdk.core.connect.HeartbeatManager.get().start(mac, stableId, s);
                }
                // 状态就绪后放行建连闸门（外部回调可能耗时，放在放行之后）。
                // 扫描恢复不再按每台终态触发：由忙闲窗口统一管（宽限期无新请求才恢复）
                established.countDown();
                // 首个调用方 + 合并进来的所有调用方，收到同一个连接结果
                listener.onConnected(s);
                notifyMergedListeners(stableId, merged -> merged.onConnected(s));
            }

            @Override
            public void onFailed(Session s, String failedStep, int errorCode, String message) {
                if (!roundFinished.compareAndSet(false, true)) {
                    return;
                }
                try {
                    if (!isCurrentRequest(request) || activeSessions.get(mac) != s) {
                        return;
                    }
                    QLog.e(TAG, "连接失败 mac=" + mac + " 步骤=" + failedStep
                            + " errorCode=" + errorCode + " message=" + message);
                    String failMsg = "步骤[" + failedStep + "]失败: " + message;
                    // 整轮重试：某一步失败不原地重试，而是清理后从头再来（默认失败重试 1 次）
                    int attempt = request.nextConnectAttempt();
                    if (attempt < request.getMaxConnectAttempts()) {
                        QLog.w(TAG, "连接失败，整轮重试 " + attempt + "/" + request.getMaxConnectAttempts()
                                + " stableId=" + stableId + "（" + failMsg + "）");
                        retryRound(s, request, mac, stableId, attempt, failedStep);
                        return;
                    }
                    // 全部尝试耗尽：重连轮次中继续下一轮；否则终态失败
                    ReconnectPolicy rp = policyByStableId.get(stableId);
                    if (rp != null) {
                        QLog.w(TAG, "重连轮次连接失败，继续下一轮自动重连 stableId=" + stableId);
                        releaseInternal(mac, true, request); // 清理本轮连接状态，保留重连登记
                        scheduleNextReconnectAttempt(request, mac, stableId, rp);
                        return;
                    }
                    notifyMergedListeners(stableId, merged -> merged.onFailed(mac, errorCode, failMsg));
                    listener.onFailed(mac, errorCode, failMsg);
                    releaseInternal(mac, false, request);
                } finally {
                    // 无论哪条路径（重试/最终失败），都放行建连闸门；
                    // 扫描继续停着（重试路径要靠广播拿新鲜地址），由忙闲窗口统一恢复
                    established.countDown();
                }
            }
        };

        // 扫描让路由忙闲窗口统一驱动（acquireSlot 起止评估），这里不再按每台建连停/启

        // 分流：协议覆写了 connectSteps() 走自定义流程，否则走默认流程（零配置）
        // 两条流程在「GATT 建立后」由引擎统一收尾（removeBond 策略 + discoverServices + onGattReady）
        try {
            synchronized (requestLock) {
                if (!isCurrentRequest(request) || activeSessions.get(mac) != session) {
                    gateLatchByMac.remove(mac, established);
                    return;
                }
                if (steps != null && !steps.isEmpty()) {
                    connectionEngine.connect(session, steps, plugin, connectListener);
                } else {
                    connectionEngine.connectDefault(session, plugin, request.getConnectParams(), connectListener);
                }
            }
        } catch (RuntimeException e) {
            // 建连流程同步抛异常：不会有终态回调，闸门 latch 靠超时放行（下方 await 兜底）
            throw e;
        }

        // 按协议给建连和配对留足时间，再放行下一台。
        try {
            long roundTimeoutMs = connectionEngine.connectionRoundTimeoutMs(plugin, steps);
            if (!established.await(roundTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                synchronized (requestLock) {
                    if (established.getCount() != 0 && !connectedStableIds.contains(stableId)) {
                        connectListener.onFailed(session, "Connect",
                                com.qingzhu.ble.sdk.core.common.ErrorCode.CONNECT_TIMEOUT,
                                "整轮建连超时：" + (roundTimeoutMs / 1000) + "s");
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            gateLatchByMac.remove(mac, established);
        }
    }

    /**
     * 连接失败后的整轮重试：清理当前失败的连接状态（槽位/GATT），
     * 等从机复位后重新 executeConnect。
     *
     * <p>扫描缓存只在"链路真的建立过"（发现服务/认证等步骤失败）时清——那种情况断开可能换址；
     * 连接步骤（Connect）就失败说明链路根本没建立，地址不会变，保留缓存可以直接重试。
     * 以前这里无条件清缓存，导致：一次 133 失败 → 缓存没了 → 干等设备重新广播 →
     * 15s 超时 → 再重试，单台白花 17 秒（实测 V3 设备广播间隔长，一次都没扫到）。
     */
    private void retryRound(
            Session session,
            ConnectRequest request,
            String mac,
            String stableId,
            int attempt,
            String failedStep
    ) {
        // 必须在 SessionRegistry.remove 之前取 client：remove 会 session.clear() 清空全部属性，
        // 之后再取永远是 null → GATT 不 disconnect/close → 系统保持到从机的链路，从机不再广播
        //（表现为设备关机再开机后扫不到，重启 App / 开关蓝牙才恢复）
        GattClient client;
        synchronized (requestLock) {
            if (!isCurrentRequest(request) || !activeSessions.remove(mac, session)) {
                return;
            }
            client = session.get(SessionKeys.GATT_CLIENT);
            activeMacByStableId.remove(stableId, mac);
            SessionRegistry.remove(mac);
        }
        boolean linkEstablished = failedStep != null
                && !"Connect".equalsIgnoreCase(failedStep);
        if (linkEstablished) {
            // 链路建立过再断开：设备可能换址（TXPGGP 一类），旧地址作废，重连必须等新广播
            com.qingzhu.ble.sdk.core.scan.ScanCache.getInstance().remove(stableId);
        } else {
            QLog.d(TAG, "连接阶段失败（链路未建立），保留扫描缓存地址直接重试 stableId=" + stableId);
        }
        long retryDelayMs = Math.min(RETRY_BASE_DELAY_MS * Math.max(1, attempt), RETRY_MAX_DELAY_MS);
        QLog.d(TAG, "连接失败重试退避 " + retryDelayMs + "ms stableId=" + stableId
                + " attempt=" + attempt);
        Runnable retry = () -> executeConnect(request);
        if (client != null) {
            client.disconnect(() -> settleScheduler.schedule(retry, retryDelayMs,
                    java.util.concurrent.TimeUnit.MILLISECONDS));
        } else {
            settleScheduler.schedule(retry, retryDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 注入建连窗口的扫描让路动作（平台适配层调用）。
     *
     * <p>连接与扫描共用射频窗口：扫描占空比高时，系统会把 connectGatt 排到十几秒甚至几十秒后，
     * 上层连接兜底超时先到 → 判失败 → 立刻发起下一台 → 队列越积越长（「所有设备卡在连接中」）。
     * 建连期间让扫描停一下，连接通常 1~2 秒建立。
     *
     * <p>动作按「连接池忙闲窗口」触发（不按每台建连）：忙 = 有等待/在途的建连请求，
     * 停扫一次并撑到闲下；闲满宽限期（{@link #SCAN_RESUME_GRACE_MS}）恢复一次。
     * 批量 N 台建连只产生 1 对停/启，避开系统 30s/5 次的 startScan 静默限流；
     * 中途追加任务只要在宽限期内跟上，窗口自动延长（不需要上层有「批量」语义）。
     */
    public void setConnectScanGate(Runnable suspend, Runnable resume) {
        this.scanSuspendAction = suspend;
        this.scanResumeAction = resume;
    }

    /**
     * 建连忙闲窗口评估：忙 = 停扫一次并撑住；闲满宽限期 = 恢复一次。
     * 由 acquireSlot 起止、请求入队（waitingQueue / pendingByStableId）等忙闲变迁点调用。
     * 宽限期内来新任务：取消恢复计时，窗口无缝延长。
     */
    private void evaluateScanGate() {
        synchronized (scanGateLock) {
            if (connectWorkPending()) {
                if (scanResumeFuture != null) {
                    scanResumeFuture.cancel(false);
                    scanResumeFuture = null;
                }
                if (!scanSuspendedByPool) {
                    scanSuspendedByPool = true;
                    QLog.d(TAG, "建连忙窗口开始：暂停系统扫描（闲满 " + SCAN_RESUME_GRACE_MS + "ms 后恢复）");
                    runScanGateAction(scanSuspendAction, "暂停扫描失败（忽略，继续建连）");
                }
            } else if (scanSuspendedByPool && scanResumeFuture == null) {
                scanResumeFuture = settleScheduler.schedule(() -> {
                    synchronized (scanGateLock) {
                        scanResumeFuture = null;
                        if (connectWorkPending() || !scanSuspendedByPool) {
                            return; // 宽限期内又来任务（竞态兜底）：窗口继续，不动扫描
                        }
                        scanSuspendedByPool = false;
                        QLog.d(TAG, "建连忙窗口结束：恢复系统扫描");
                        runScanGateAction(scanResumeAction, "恢复扫描失败（忽略）");
                    }
                }, SCAN_RESUME_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        }
    }

    /**
     * 连接池是否有等待/在途的建连工作。
     * 已连接保持中的设备不算——建连完成后它们不再抢建连射频；轮到下一台建连时窗口自然重启。
     *
     * <p>等设备广播的请求（waitingScanByStableId）<b>故意不算</b>：它们恰恰需要扫描活着
     * （等广播 → 停扫 → 永远等不到 → 自锁）。忙窗口因等广播请求而归零时，宽限期后扫描恢复，
     * 设备重新广播被扫到 → 下一轮建连 → 窗口重启。此时在途建连仍在的话，等广播的设备
     * 最多多等「当前台建连完 + 宽限期」（数秒），远小于 30s 等待超时。
     */
    private boolean connectWorkPending() {
        return gateInFlight.get() > 0
                || !waitingQueue.isEmpty()
                || !pendingByStableId.isEmpty();
    }

    /** 执行扫描让路动作（未注入 = 空操作；异常吞掉不阻断连接流程） */
    private void runScanGateAction(Runnable action, String errorMsg) {
        if (action == null) {
            return;
        }
        try {
            action.run();
        } catch (Exception e) {
            QLog.e(TAG, errorMsg, e);
        }
    }

    /** 把连接结果分发给"连接进行中"合并进来的所有调用方 */
    private void notifyMergedListeners(String stableId, java.util.function.Consumer<PoolConnectListener> notify) {
        java.util.List<PoolConnectListener> merged = mergedListenersByStableId.remove(stableId);
        if (merged != null) {
            QLog.d(TAG, "分发连接结果给 " + merged.size() + " 个合并的调用方 stableId=" + stableId);
            for (PoolConnectListener l : merged) {
                try {
                    notify.accept(l);
                } catch (Exception e) {
                    QLog.e(TAG, "合并回调异常（忽略，继续分发）", e);
                }
            }
        }
    }

    /** 断开/连接失败时释放槎位，并尝试把全局等待队列里的下一个请求补上来。
     *  这是"主动断开"入口：意外断开走 {@link #onUnexpectedDisconnect}（会驱动自动重连）。 */
    public void release(String mac) {
        releaseInternal(mac, false, null);
    }

    /**
     * 释放清理。
     * @param preserveReconnect true = 重连轮次中的失败清理：<b>保留</b>重连登记
     *          （{@code policyByStableId}），下一轮重连照常调度；false = 用户主动断开，
     *          撤销重连登记（未发起的重连就此取消）。
     */
    private void releaseInternal(String mac, boolean preserveReconnect, ConnectRequest expected) {
        String stableId;
        String connectionMac;
        GattClient client;
        synchronized (requestLock) {
            if (expected != null && !isCurrentRequest(expected)) {
                return;
            }
            stableId = stableIdByMac.get(mac);
            connectionMac = stableId == null ? mac : activeMacByStableId.getOrDefault(stableId, mac);
            Session session = activeSessions.remove(connectionMac);
            client = session == null ? null : session.get(SessionKeys.GATT_CLIENT);
            if (stableId != null && !preserveReconnect) {
                activeRequestByStableId.remove(stableId);
                waitingScanByStableId.remove(stableId);
                pendingByStableId.remove(stableId);
                waitingQueue.removeIf(request -> stableId.equals(request.getDevice().getStableId()));
                stableIdByMac.entrySet().removeIf(entry -> stableId.equals(entry.getValue()));
                policyByStableId.remove(stableId);
            }
            if (stableId != null) {
                activeMacByStableId.remove(stableId);
                connectedStableIds.remove(stableId);
                if (client != null) {
                    releasingStableIds.add(stableId);
                }
            }
            SessionRegistry.remove(connectionMac);
            com.qingzhu.ble.sdk.core.connect.HeartbeatManager.get().stop(connectionMac);
            // 取消的请求不再回调终态，主动放行建连闸门。
            java.util.concurrent.CountDownLatch gate = gateLatchByMac.get(connectionMac);
            if (gate != null) {
                gate.countDown();
            }
        }
        if (stableId != null) {
            // 保留 ScanCache 里的地址，不清：短连接场景（连 → 发 → 断，如批量刷图）下一次点击
            // 可以直接复用刚扫到的地址秒连；以前这里清缓存，导致每台设备都要「干等重新广播」
            // （广播间隔长的设备 15s 都等不到，表现为「一个设备也很难连」）。
            // 地址确实变了（部分设备断连换址）也不怕：连旧地址会失败，ConnectionPool 在
            // 连接失败（retryRound / hardCleanupForReconnectFailure）时再清缓存并等新广播。
            // UI 层的行数据是 QDevice 快照，不受影响，新广播到达会自行刷新。
            QLog.d(TAG, "【断开】", "保留扫描缓存地址 stableId=" + stableId + "（下次可直接重连，地址失效时连接失败再清）");
            // 连接尚未建立就已释放（如用户在连接中点断开）：合并等待的调用方统一收到失败，避免悬挂
            notifyMergedListeners(stableId, merged -> merged.onFailed(mac,
                    com.qingzhu.ble.sdk.core.common.ErrorCode.INTERNAL_ERROR, "连接已被取消/断开"));
            if (client != null) {
                QLog.d(TAG, "【断开】", "释放连接 mac=" + connectionMac + "（等待底层 GATT 完全关闭）");
                client.disconnect(() -> onReleaseCompleted(connectionMac, stableId));
            }
        }
        drainWaitingQueue();
    }

    /**
     * 底层 GATT 完全关闭：先不解除释放标记——再等 RELEASE_SETTLE_MS 给从机复位，
     * 之后执行该设备排队的连接请求（取最后一次点击）。等待期间新请求照常进队列并被覆盖。
     */
    private void onReleaseCompleted(String mac, String stableId) {
        final long settleMs = releaseSettleMs();
        QLog.i(TAG, "【断开】", "设备已完全释放 mac=" + mac + "，等待从机复位 " + settleMs + "ms 后接受重连");
        ConnectRequest pending = stableId != null ? pendingByStableId.remove(stableId) : null;
        settleScheduler.schedule(() -> {
            if (stableId != null) {
                releasingStableIds.remove(stableId);
            }
            // 复位等待期间新来的点击（覆盖 pending 旧值）优先
            ConnectRequest latest = stableId != null ? pendingByStableId.remove(stableId) : null;
            ConnectRequest request = latest != null ? latest : pending;
            if (request != null) {
                executeConnect(request);
                return;
            }
            drainWaitingQueue();
        }, settleMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 链路意外断开（非用户主动断开）：清理状态 → 通知调用方 → 按 ReconnectPolicy 自动重连。
     * 重连复用既有机制：等从机复位 + 扫描缓存重新有新鲜地址（设备重新广播被扫到）才真正发 GATT 连接；
     * 重连成功 → onConnected 再次回调且计数重置；全部耗尽 → onFailed(CONNECTION_LOST)。
     * 用户在重连等待期间主动 release(mac) 会撤销登记，未发起的重连就此取消。
     */
    private void onUnexpectedDisconnect(String stableId, String mac) {
        // 意外断开：停止心跳（重连成功后 onConnected 会重新启动）
        com.qingzhu.ble.sdk.core.connect.HeartbeatManager.get().stop(mac);
        // 已在主动释放流程中（release 先标记了 releasing）？那不是"意外"，交给原流程收尾
        if (releasingStableIds.contains(stableId) || !connectedStableIds.remove(stableId)) {
            QLog.d(TAG, "【断开】", "断开事件来自主动释放流程，跳过意外断开处理 stableId=" + stableId);
            return;
        }
        ConnectRequest request = activeRequestByStableId.get(stableId);
        Session session = activeSessions.remove(mac);
        // 必须在 SessionRegistry.remove（会 session.clear()）之前取 client，否则拿到 null → GATT 泄漏
        GattClient client = session != null ? session.get(SessionKeys.GATT_CLIENT) : null;
        activeMacByStableId.remove(stableId);
        // 注意：policyByStableId 不能在这里移除——它是"重连是否被用户撤销"的判断依据，
        // 重连全程保持登记，仅在用户主动 release 或重试耗尽时移除
        com.qingzhu.ble.sdk.core.scan.ScanCache.getInstance().remove(stableId); // 地址已失效，重连等重新广播
        notifyMergedListeners(stableId, merged -> merged.onFailed(mac,
                com.qingzhu.ble.sdk.core.common.ErrorCode.CONNECTION_LOST, "链路意外断开"));
        if (session != null) {
            SessionRegistry.remove(mac);
        }
        if (request == null) {
            // 没有重连登记也必须关闭 GATT，否则泄漏
            if (client != null) {
                client.disconnect(null);
            }
            drainWaitingQueue();
            return;
        }
        ReconnectPolicy policy = request.getReconnectPolicy();
        QLog.w(TAG, "链路意外断开 stableId=" + stableId + " mac=" + mac
                + " 重连策略=" + policy + "（从机复位 + 重连间隔后自动重连）");
        releasingStableIds.add(stableId); // 意外断开后同样要给从机复位时间，期间新请求排队
        Runnable afterClosed = () -> settleScheduler.schedule(() -> {
            releasingStableIds.remove(stableId);
            // 等待期间用户主动 release 过 → 登记被撤销，取消重连
            if (!isCurrentRequest(request) || !policyByStableId.containsKey(stableId)) {
                QLog.d(TAG, "自动重连已取消（用户主动断开）stableId=" + stableId);
                drainWaitingQueue();
                return;
            }
            scheduleNextReconnectAttempt(request, mac, stableId, policy);
        }, RELEASE_SETTLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (client != null) {
            client.disconnect(() -> afterClosed.run()); // 链路虽死也走 disconnect 收尾（close GATT 对象防泄漏，onClosed 必达）
        } else {
            afterClosed.run();
        }
    }

    /**
     * 调度下一轮自动重连：消耗一次重连计数，按策略间隔后重新 {@link #executeConnect}。
     * 计数耗尽 → 终态失败（onFailed）。这一方法是重连循环的<b>唯一推进点</b>——
     * 等待广播超时、连接失败等"本轮未成功"的出口都必须回到这里，否则重连次数形同虚设。
     */
    private void scheduleNextReconnectAttempt(ConnectRequest request, String mac, String stableId,
                                              ReconnectPolicy policy) {
        if (!isCurrentRequest(request)) {
            return;
        }
        int attempt = request.nextReconnectAttempt();
        if (attempt > policy.getMaxRetries()) {
            activeRequestByStableId.remove(stableId, request);
            QLog.e(TAG, "自动重连 " + policy.getMaxRetries() + " 次均失败 stableId=" + stableId);
            // 主动清理：确保底层连接彻底断开 + 清空扫描缓存。设备重新上电后若系统仍残留
            // 到旧地址的连接状态，会把它当"已连接"而不上报其广播（表现为列表永远不显示）；
            // 这里主动走一遍断连收尾，把残留的连接/缓存清干净，等设备下一次身份帧重新进入。
            hardCleanupForReconnectFailure(stableId, mac);
            policyByStableId.remove(stableId);
            notifyMergedListeners(stableId, merged -> merged.onFailed(mac,
                    com.qingzhu.ble.sdk.core.common.ErrorCode.CONNECTION_LOST,
                    "链路意外断开，自动重连 " + policy.getMaxRetries() + " 次均失败"));
            request.getListener().onFailed(mac, com.qingzhu.ble.sdk.core.common.ErrorCode.CONNECTION_LOST,
                    "链路意外断开，自动重连 " + policy.getMaxRetries() + " 次均失败");
            drainWaitingQueue();
            return;
        }
        request.getListener().onUnexpectedDisconnected(mac, attempt, policy.getMaxRetries());
        long delay = policy.intervalForAttempt(attempt);
        QLog.d(TAG, "自动重连第 " + attempt + "/" + policy.getMaxRetries()
                + " 次，" + delay + "ms 后发起 stableId=" + stableId);
        settleScheduler.schedule(() -> {
            // 发起前再次检查：用户可能刚主动断开
            if (policyByStableId.containsKey(stableId)) {
                executeConnect(request);
            } else {
                QLog.d(TAG, "自动重连已取消（用户主动断开）stableId=" + stableId);
                drainWaitingQueue();
            }
        }, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 心跳判离线（设备假死，系统未回调断开）：主动触发「意外断开 + 自动重连」流程。
     * 与 {@link #onUnexpectedDisconnect} 共享同一套收尾逻辑——清理状态 → 通知调用方 →
     * 按 {@link ReconnectPolicy} 自动重连。
     */
    public void notifyHeartbeatOffline(String stableId, String mac) {
        QLog.w(TAG, "【断开】", "心跳判离线，触发意外断开 + 重连流程 stableId=" + stableId + " mac=" + mac);
        onUnexpectedDisconnect(stableId, mac);
    }

    /**
     * 按 stableId 从扫描缓存解析"可连接设备"：
     * - 缓存没有记录 → null（等重新广播）；
     * - 该协议不要求新鲜度（阈值 &le; 0，默认）→ 缓存里有就直接用（地址稳定协议，连不上走失败/重试兜底）；
     * - 该协议配置了新鲜度阈值（地址轮换协议）→ 要求在阈值时间内被扫到过，否则 null。
     */
    private QDevice resolveConnectableDevice(String stableId) {
        QDevice cached = com.qingzhu.ble.sdk.core.scan.ScanCache.getInstance().get(stableId);
        if (cached == null) {
            return null;
        }
        ProtocolType type = cached.getProtocolType();
        long threshold = AddressFreshnessPolicy.getThreshold(
                type != null ? type.getId() : null);
        if (threshold <= 0 || cached.isInRange(threshold)) {
            return cached;
        }
        return null;
    }

    /**
     * 执行一个连接请求的统一入口：以"扫描缓存里有没有该设备的记录"作为地址判据。
     * - 有记录且通过该协议的新鲜度检查（默认不检查）→ 直接连接；
     * - 没有记录 / 地址轮换协议且地址过期 → 挂起等待，设备重新被扫到后自动连接，
     *   超时（WAIT_SCAN_TIMEOUT_MS）则失败并提示。
     */
    private void executeConnect(ConnectRequest request) {
        if (!isCurrentRequest(request)) {
            return;
        }
        String stableId = request.getDevice().getStableId();
        QDevice connectable = resolveConnectableDevice(stableId);
        if (connectable != null) {
            QLog.d(TAG, "扫描缓存命中，直接连接 stableId=" + stableId + " mac=" + connectable.getMac());
            acquireSlot(request, connectable);
            return;
        }
        waitForDeviceReappear(request);
    }

    /** 等待设备重新被扫到（每 300ms 查一次缓存；同一设备重复点击只保留最后一次请求） */
    private void waitForDeviceReappear(ConnectRequest request) {
        String stableId = request.getDevice().getStableId();
        waitingScanByStableId.compute(stableId, (id, previous) -> isCurrentRequest(request) ? request : previous);
        long deadline = System.currentTimeMillis() + WAIT_SCAN_TIMEOUT_MS;
        QLog.d(TAG, "设备暂无新鲜扫描数据，等待重新广播 stableId=" + stableId
                + "（最长 " + WAIT_SCAN_TIMEOUT_MS / 1000 + "s，期间重复点击会更新请求）");
        final java.util.concurrent.ScheduledFuture<?>[] holder = new java.util.concurrent.ScheduledFuture<?>[1];
        holder[0] = settleScheduler.scheduleWithFixedDelay(() -> {
            try {
                if (!isCurrentRequest(request) || waitingScanByStableId.get(stableId) != request) {
                    holder[0].cancel(false); // 被更新的请求替代，本任务作废
                    return;
                }
                QDevice fresh = resolveConnectableDevice(stableId);
                if (fresh != null) {
                    waitingScanByStableId.remove(stableId, request);
                    holder[0].cancel(false);
                    QLog.d(TAG, "设备重新被扫到，执行连接 stableId=" + stableId + " mac=" + fresh.getMac());
                    acquireSlot(request, fresh);
                    return;
                }
                if (System.currentTimeMillis() >= deadline) {
                    waitingScanByStableId.remove(stableId, request);
                    holder[0].cancel(false);
                    QLog.e(TAG, "等待设备重新广播超时 stableId=" + stableId);
                    ReconnectPolicy rp = policyByStableId.get(stableId);
                    if (rp != null) {
                        // 重连轮次中：等不到广播也算本轮失败，继续下一轮（直到重连次数耗尽）
                        QLog.w(TAG, "本轮等待广播超时，继续自动重连 stableId=" + stableId);
                        scheduleNextReconnectAttempt(request, request.getMac(), stableId, rp);
                        return;
                    }
                    String msg = "等待设备重新广播超时（" + WAIT_SCAN_TIMEOUT_MS / 1000
                            + "s），请确认设备在广播范围内";
                    activeRequestByStableId.remove(stableId, request);
                    // 整轮重试后残留的合并调用方也要收到最终失败（避免悬挂）
                    notifyMergedListeners(stableId, merged -> merged.onFailed(request.getMac(),
                            com.qingzhu.ble.sdk.core.common.ErrorCode.RESCAN_TIMEOUT, msg));
                    request.getListener().onFailed(request.getMac(),
                            com.qingzhu.ble.sdk.core.common.ErrorCode.RESCAN_TIMEOUT, msg);
                }
            } catch (Exception e) {
                QLog.e(TAG, "等待扫描任务异常", e);
            }
        }, 300, 300, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 重连耗尽后的主动清理：清掉这台设备残留的连接状态与扫描缓存。
     * 场景：设备关机再开机后，系统可能仍残留到旧地址的连接状态，把它当"已连接"而不上报广播——
     * 主动走一遍断连收尾，保证下一次身份帧到来时能从干净状态重新进入。
     */
    private void hardCleanupForReconnectFailure(String stableId, String mac) {
        // 清扫描缓存：地址已失效，重连（若有）必须等设备重新广播被扫到
        com.qingzhu.ble.sdk.core.scan.ScanCache.getInstance().remove(stableId);
        // 清残留的释放标记/活动映射/会话，避免"连接中"假象
        releasingStableIds.remove(stableId);
        activeMacByStableId.remove(stableId);
        connectedStableIds.remove(stableId);
        stableIdByMac.remove(mac);
        SessionRegistry.remove(mac);
        // 兜底：回收不属于任何活动连接的孤儿 GATT（泄漏的 GATT 会让从机保持"已连接"而不广播）
        com.qingzhu.ble.sdk.core.platform.AndroidGattClient.closeOrphanGatts(this::isActiveMac);
        QLog.d(TAG, "重连失败清理完成：已断开并清空扫描缓存 stableId=" + stableId + " mac=" + mac
                + "（等设备下一次广播身份帧重新进入）");
    }

    /** 全局等待队列补位（槎位空闲时取队首） */
    private void drainWaitingQueue() {
        if (activeSessions.size() < maxPoolSize) {
            ConnectRequest next;
            while ((next = waitingQueue.poll()) != null) {
                if (isCurrentRequest(next)) {
                    executeConnect(next);
                    return;
                }
            }
        }
    }

    public int getActiveCount() {
        return activeSessions.size();
    }

    /** 该地址是否属于连接池里的活动连接（含连接进行中；含重寻址后的实际 GATT 地址） */
    public boolean isActiveMac(String mac) {
        if (mac == null) {
            return false;
        }
        for (java.util.Map.Entry<String, Session> e : activeSessions.entrySet()) {
            if (e.getKey().equalsIgnoreCase(mac)) {
                return true;
            }
            String gattAddr = e.getValue().get(SessionKeys.CURRENT_GATT_ADDR);
            if (gattAddr != null && gattAddr.equalsIgnoreCase(mac)) {
                return true;
            }
        }
        return false;
    }

    /** 活动连接地址（诊断用） */
    public java.util.Set<String> getActiveMacs() {
        return new java.util.HashSet<>(activeSessions.keySet());
    }

    public int getWaitingCount() {
        return waitingQueue.size();
    }

    /** 释放中（GATT 异步断开未完成）的设备数，诊断用 */
    public int getReleasingCount() {
        return releasingStableIds.size();
    }

    public int getCorePoolSize() {
        return corePoolSize;
    }

    /** @deprecated 语义已并入「并发容量」，用 {@link #getConcurrencyCapacity()}；本方法为了兼容保留 */
    @Deprecated
    public int getMaxPoolSize() {
        return getConcurrencyCapacity();
    }

    // ================= 并发容量（"同时连接几台"的唯一权威） =================
    //
    // 这里是整个 SDK 里唯一持有"生效并发数"的地方：
    //   · core 内置自适应只产出"建议值"，由门面调 setConcurrencyCapacity 写进来；
    //   · SDK 策略想钉死一个数，调 lockConcurrencyCapacity（拒绝后续一切写入）；
    //   · 任何要用"同时几台"的地方（门面建批量 worker、上层做并发决策）都必须读 getConcurrencyCapacity。
    // 这样"建议"与"生效"分离：算法可以随便建议，但生效永远是池子说了算。

    /**
     * 当前<b>生效</b>的并发容量：强制值优先，其次是被设置的值。
     * 上层要用"同时几台"时必须读这里，不要另存一份。
     */
    public int getConcurrencyCapacity() {
        return forcedCapacity > 0 ? forcedCapacity : maxPoolSize;
    }

    /** 是否处于强制状态（被 SDK 策略锁定：外部调整会被忽略） */
    public boolean isConcurrencyCapacityLocked() {
        return forcedCapacity > 0;
    }

    /**
     * 设置并发容量（常规路径）。处于强制状态时<b>忽略</b>——强制优先于任何建议。
     * core 内置自适应的建议值、使用方的手动校准都走这里。
     */
    public void setConcurrencyCapacity(int capacity) {
        if (forcedCapacity > 0) {
            QLog.d(TAG, "并发容量已被强制为 " + forcedCapacity + "，忽略设置请求 " + capacity);
            return;
        }
        applyCapacity(capacity);
    }

    /**
     * 强制锁定并发容量（SDK 策略，优先级最高）：覆盖设置值，且后续
     * {@link #setConcurrencyCapacity(int)} 一律被忽略，直到 {@link #unlockConcurrencyCapacity()}。
     *
     * <p>注意：这是<b>运行期策略</b>，不持久化——由集成方在 init 后按需设置。
     */
    public void lockConcurrencyCapacity(int capacity) {
        forcedCapacity = sanitizeCapacity(capacity);
        applyCapacity(forcedCapacity);
        QLog.w(TAG, "并发容量被强制锁定为 " + forcedCapacity + "（此后外部设置一律忽略）");
    }

    /** 解除强制锁定：恢复用最近一次设置的并发容量 */
    public void unlockConcurrencyCapacity() {
        if (forcedCapacity == 0) {
            return;
        }
        int unlocked = forcedCapacity;
        forcedCapacity = 0;
        QLog.w(TAG, "并发容量解除强制锁定（原 " + unlocked + "，当前生效 " + maxPoolSize + "）");
        drainWaitingQueue();
    }

    private void applyCapacity(int capacity) {
        int next = sanitizeCapacity(capacity);
        int previous = maxPoolSize;
        if (next == previous) {
            return;
        }
        maxPoolSize = next;
        QLog.d(TAG, "并发容量 " + previous + " → " + next);
        if (next > previous) {
            drainWaitingQueue(); // 放宽容量后，让排队的连接请求有机会补位
        }
    }

    private int sanitizeCapacity(int capacity) {
        return Math.max(corePoolSize, capacity);
    }
}
