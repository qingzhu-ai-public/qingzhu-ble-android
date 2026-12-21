// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Qingzhu BLE SDK contributors

package com.qingzhu.ble.sdk.core.kernel;

import android.os.Looper;

import com.qingzhu.ble.sdk.core.api.QCommand;
import com.qingzhu.ble.sdk.core.api.QTask;
import com.qingzhu.ble.sdk.core.api.Subscription;
import com.qingzhu.ble.sdk.core.api.TaskResult;
import com.qingzhu.ble.sdk.core.api.TaskSnapshot;
import com.qingzhu.ble.sdk.core.api.TaskStage;
import com.qingzhu.ble.sdk.core.api.TaskState;
import com.qingzhu.ble.sdk.core.ble.BleAdapter;
import com.qingzhu.ble.sdk.core.common.ErrorCode;
import com.qingzhu.ble.sdk.core.connect.ConnectParams;
import com.qingzhu.ble.sdk.core.device.QDevice;
import com.qingzhu.ble.sdk.core.pool.ReconnectPolicy;
import com.qingzhu.ble.sdk.core.protocol.ProtocolType;
import com.qingzhu.ble.sdk.core.settings.BleSettings;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class QTaskPoolIntentTest {

    private FakeBleAdapter adapter;
    private QTaskPool pool;
    private QDevice device;

    @Before
    public void setUp() {
        adapter = new FakeBleAdapter();
        pool = new QTaskPool(adapter, 0);
        pool.setMaxPendingIntents(8);
        device = new QDevice("AA:BB:CC:DD:EE:01", "device", -40, ProtocolType.of("test"));
    }

    @After
    public void tearDown() {
        BleSettings.get().reset("ble.commandTimeoutMs");
    }

    /** 创建任务并连接成功，返回处于 CONNECTED 的任务 */
    private QTask connectedTask() {
        QTask task = pool.createTask(device);
        task.connect(null);
        idle();
        assertNotNull(adapter.connectSink);
        adapter.connectSink.onConnected(device.getMac());
        idle();
        assertEquals(TaskState.CONNECTED, task.getState());
        return task;
    }

    @Test
    public void createTaskReplacesExistingTask() {
        QTask first = pool.createTask(device);
        QTask second = pool.createTask(device);

        assertTrue(first.isDeleted());
        assertNotSame(first, second);
        assertSame(second, pool.getTask(device.getMac()));
        assertEquals(1, pool.snapshots().size());
    }

    @Test
    public void getTaskOnlyQueriesAndNeverCreates() {
        assertNull(pool.getTask("AA:BB:CC:DD:EE:99"));
        assertEquals(0, pool.snapshots().size());
    }

    @Test
    public void deleteTaskRemovesFromPool() {
        QTask task = pool.createTask(device);
        pool.deleteTask(device.getMac());

        assertTrue(task.isDeleted());
        assertNull(pool.getTask(device.getMac()));
        assertEquals(0, pool.snapshots().size());
    }

    @Test
    public void sendOnDeletedTaskCallsBackClosed() {
        QTask task = pool.createTask(device);
        task.delete();
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{}").build(), results::add);
        idle();

        assertEquals(1, results.size());
        assertFalse(results.get(0).isSuccess());
        assertEquals(TaskStage.CLOSED, results.get(0).stage());
    }

    @Test
    public void connectAgainWhenConnectedSucceedsWithoutReconnecting() {
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();

        task.connect(results::add);
        idle();

        assertEquals(1, adapter.connectCalls);
        assertEquals(1, results.size());
        assertTrue(results.get(0).isSuccess());
        assertEquals(TaskState.CONNECTED, task.getState());
    }

    @Test
    public void connectAgainWhileConnectingWaitsForTheSameGattAttempt() {
        QTask task = pool.createTask(device);
        List<TaskResult> results = new ArrayList<>();
        task.connect(results::add);
        idle();

        task.connect(results::add);
        idle();
        assertEquals(1, adapter.connectCalls);
        assertEquals(0, adapter.disconnectCalls);
        assertTrue(results.isEmpty());

        adapter.connectSink.onConnected(device.getMac());
        idle();
        assertEquals(TaskState.CONNECTED, task.getState());
        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(TaskResult::isSuccess));
    }

    @Test
    public void sendSuccessCallsBackPayloadOnce() {
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{\"a\":1}").keepConnected().build(), results::add);
        waitForSendCount(1);
        adapter.sendSink.onDone("echo");
        idle();

        assertEquals(1, results.size());
        assertTrue(results.get(0).isSuccess());
        assertEquals("echo", results.get(0).payload());
        assertEquals(TaskState.CONNECTED, task.getState());
    }

    @Test
    public void cancelWhileSendingKeepsConnectionIfConnectedBefore() {
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();
        task.send(QCommand.builder().send("{}").keepConnected().build(), results::add);
        waitForSendCount(1);
        assertEquals(TaskState.SENDING, task.getState());

        task.cancel();
        idle();

        assertEquals(TaskState.CONNECTED, task.getState());
        assertEquals(0, adapter.disconnectCalls);
        assertEquals(1, adapter.abortCalls);
        assertEquals(1, results.size());
        assertEquals(TaskStage.CANCEL, results.get(0).stage());
        assertFalse(task.isDeleted());
    }

    @Test
    public void cancelWhileConnectingReturnsToDisconnected() {
        QTask task = pool.createTask(device);
        List<TaskResult> results = new ArrayList<>();
        task.connect(results::add);
        idle();
        assertEquals(TaskState.CONNECTING, task.getState());

        task.cancel();
        idle();

        assertEquals(TaskState.READY, task.getState());
        assertEquals(1, adapter.disconnectCalls);
        assertEquals(1, results.size());
        assertEquals(TaskStage.CANCEL, results.get(0).stage());
        assertFalse(task.isDeleted());
    }

    @Test
    public void deleteWhileSendingAbortsDisconnectsAndRemoves() {
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();
        task.send(QCommand.builder().send("{}").keepConnected().build(), results::add);
        waitForSendCount(1);

        task.delete();
        idle();

        assertTrue(task.isDeleted());
        assertEquals(1, adapter.abortCalls);
        assertEquals(1, adapter.disconnectCalls);
        assertNull(pool.getTask(device.getMac()));
        assertEquals(1, results.size());
        assertEquals(TaskStage.DELETE, results.get(0).stage());
    }

    @Test
    public void disconnectKeepsTaskInPool() {
        QTask task = connectedTask();
        task.disconnect();
        idle();

        assertFalse(task.isDeleted());
        assertSame(task, pool.getTask(device.getMac()));
    }

    @Test
    public void staleConnectedCallbackOfReplacedTaskDoesNotDropSharedLink() {
        QTask first = pool.createTask(device);
        first.connect(null);
        idle();
        BleAdapter.ConnectSink firstSink = adapter.connectSink;
        assertNotNull(firstSink);

        // 快速重进：新任务替换旧任务（旧任务被删除并发起一次断开）
        QTask second = pool.createTask(device);
        second.connect(null);
        idle();
        int disconnectsBefore = adapter.disconnectCalls;

        // 底层共享的同一条链路连上了：旧任务的迟到回调不能把它断掉
        firstSink.onConnected(device.getMac());
        idle();

        assertEquals(disconnectsBefore, adapter.disconnectCalls);
        assertTrue(first.isDeleted());
        assertFalse(second.isDeleted());
    }

    @Test
    public void deletedTaskConnectedCallbackStillDisconnectsWhenNoReplacement() {
        QTask task = pool.createTask(device);
        task.connect(null);
        idle();
        BleAdapter.ConnectSink sink = adapter.connectSink;
        task.delete();
        idle();
        int disconnectsBefore = adapter.disconnectCalls;

        sink.onConnected(device.getMac());
        idle();

        assertEquals(disconnectsBefore + 1, adapter.disconnectCalls);
    }

    @Test
    public void disconnectAfterOverridesConnectedTaskAndDisconnects() {
        QTask task = connectedTask(); // connect() 让任务带「保持连接」期望
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{}").disconnectAfter().build(), results::add);
        waitForSendCount(1);
        adapter.sendSink.onDone("ok");
        idle();

        assertEquals(1, results.size());
        assertTrue(results.get(0).isSuccess());
        assertEquals(1, adapter.disconnectCalls);
        assertEquals(TaskState.READY, task.getState());
    }

    @Test
    public void disconnectWhileSendingReallyDisconnects() {
        QTask task = connectedTask();
        task.send(QCommand.builder().send("{}").keepConnected().build(), null);
        waitForSendCount(1);
        assertEquals(TaskState.SENDING, task.getState());

        task.disconnect();
        idle();

        assertEquals(TaskState.READY, task.getState());
        assertEquals(1, adapter.abortCalls);
        assertEquals(1, adapter.disconnectCalls);
        assertFalse(task.isDeleted());
    }

    @Test
    public void observeAllStopsAfterCancel() {
        final List<List<TaskSnapshot>> received = new ArrayList<>();
        Subscription sub = pool.observeAll(this, received::add);
        idle();
        assertEquals(1, received.size()); // 注册后立即推送当前快照

        pool.createTask(device);
        idle();
        int afterCreate = received.size();
        assertTrue(afterCreate >= 2);

        sub.cancel();
        assertFalse(sub.isActive());
        pool.createTask("AA:BB:CC:DD:EE:02");
        idle();
        assertEquals(afterCreate, received.size());
    }

    @Test(expected = IllegalStateException.class)
    public void keepConnectedAndDisconnectAfterAreMutuallyExclusive() {
        QCommand.builder().send("{}").keepConnected().disconnectAfter().build();
    }

    @Test(expected = IllegalArgumentException.class)
    public void timeoutBelowUseDefaultIsRejected() {
        QCommand.builder().send("{}").timeout(-2L).build();
    }

    @Test
    public void defaultCommandTimeoutReturnsTaskTimeoutOnce() {
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{}").keepConnected().build(), results::add);
        waitForSendCount(1);
        advance(8_001L);

        assertEquals(1, results.size());
        assertFalse(results.get(0).isSuccess());
        assertEquals(TaskStage.TIMEOUT, results.get(0).stage());
        assertEquals(ErrorCode.TASK_TIMEOUT, results.get(0).code());
        assertEquals(1, adapter.abortCalls);
        assertEquals(TaskState.CONNECTED, task.getState());
    }

    @Test
    public void successBeforeTimeoutCancelsTimer() {
        BleSettings.get().commandTimeoutMs(50L);
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{}").keepConnected().build(), results::add);
        waitForSendCount(1);
        adapter.sendSink.onDone("echo");
        idle();
        advance(100L);

        assertEquals(1, results.size());
        assertTrue(results.get(0).isSuccess());
        assertEquals("echo", results.get(0).payload());
        assertEquals(0, adapter.abortCalls);
    }

    @Test
    public void timeoutZeroDisablesTimerForSingleCommand() {
        BleSettings.get().commandTimeoutMs(50L);
        QTask task = connectedTask();
        List<TaskResult> results = new ArrayList<>();

        task.send(QCommand.builder().send("{}").timeout(0L).keepConnected().build(), results::add);
        waitForSendCount(1);
        advance(100L);
        assertEquals(0, results.size());
        assertEquals(0, adapter.abortCalls);

        adapter.sendSink.onDone("ok");
        idle();
        assertEquals(1, results.size());
        assertTrue(results.get(0).isSuccess());
    }

    private void waitForSendCount(int expected) {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (adapter.sentCommands.size() < expected && System.currentTimeMillis() < deadline) {
            idle();
            try {
                Thread.sleep(5L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        idle();
        assertEquals(expected, adapter.sentCommands.size());
    }

    /** 等待一段时间后确认发送数不再增加（给可能误放的许可留出被消费的时间窗口） */
    private void assertSendCountStays(int expected) {
        long deadline = System.currentTimeMillis() + 300L;
        while (System.currentTimeMillis() < deadline) {
            idle();
            try {
                Thread.sleep(10L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        idle();
        assertEquals(expected, adapter.sentCommands.size());
    }

    /** 第二台设备（与 setUp 中的 device 地址不同）连接成功，返回处于 CONNECTED 的任务 */
    private QTask connectedSecondDevice() {
        QDevice second = new QDevice("AA:BB:CC:DD:EE:02", "device2", -50, ProtocolType.of("test"));
        QTask task = pool.createTask(second);
        task.connect(null);
        idle();
        adapter.connectSink.onConnected(second.getMac());
        idle();
        assertEquals(TaskState.CONNECTED, task.getState());
        return task;
    }

    @Test
    public void transferFollowsConnectionCapacityWhenCapacityIsOne() {
        QTask first = connectedTask();
        QTask second = connectedSecondDevice();

        first.send(QCommand.builder().send("{}").keepConnected().build(), null);
        waitForSendCount(1);
        second.send(QCommand.builder().send("{}").keepConnected().build(), null);
        assertSendCountStays(1); // 容量 1：第二台必须等第一台发完
        assertEquals(TaskState.SENDING, first.getState());
        assertEquals(TaskState.CONNECTED, second.getState());

        adapter.sendSinks.get("AA:BB:CC:DD:EE:01").onDone("ok");
        waitForSendCount(2);
        assertEquals(TaskState.SENDING, second.getState());
    }

    @Test
    public void transferFollowsConnectionCapacityWhenCapacityIsTwo() {
        adapter.concurrency = 2;
        QTask first = connectedTask();
        QTask second = connectedSecondDevice();

        first.send(QCommand.builder().send("{}").keepConnected().build(), null);
        second.send(QCommand.builder().send("{}").keepConnected().build(), null);
        waitForSendCount(2);
        assertEquals(TaskState.SENDING, first.getState());
        assertEquals(TaskState.SENDING, second.getState());
    }

    @Test
    public void loweringCapacityWhileSendingTakesEffectAfterCurrentTransfer() {
        adapter.concurrency = 2;
        QTask first = connectedTask();
        QTask second = connectedSecondDevice();
        QTask third = pool.createTask(
                new QDevice("AA:BB:CC:DD:EE:03", "device3", -60, ProtocolType.of("test")));
        third.connect(null);
        idle();
        adapter.connectSink.onConnected("AA:BB:CC:DD:EE:03");
        idle();

        first.send(QCommand.builder().send("{}").keepConnected().build(), null);
        second.send(QCommand.builder().send("{}").keepConnected().build(), null);
        waitForSendCount(2);

        // 运行中把容量调回 1：正在发的两台继续，第三台要等到 active 降到 1 以下才能进
        adapter.concurrency = 1;
        third.send(QCommand.builder().send("{}").keepConnected().build(), null);
        assertSendCountStays(2);

        adapter.sendSinks.get("AA:BB:CC:DD:EE:01").onDone("ok");
        assertSendCountStays(2); // 仍有 1 台在发，已到容量上限

        adapter.sendSinks.get("AA:BB:CC:DD:EE:02").onDone("ok");
        waitForSendCount(3);
        assertEquals(TaskState.SENDING, third.getState());
    }

    private void idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void advance(long millis) {
        Shadows.shadowOf(Looper.getMainLooper()).idle(millis, TimeUnit.MILLISECONDS);
    }

    private static final class FakeBleAdapter implements BleAdapter {
        int connectCalls;
        int disconnectCalls;
        int abortCalls;
        int concurrency = 1;
        ConnectSink connectSink;
        SendSink sendSink;
        final Map<String, SendSink> sendSinks = new HashMap<>();
        final List<String> sentCommands = new ArrayList<>();

        @Override
        public void startScan(ScanSink sink) {
        }

        @Override
        public void stopScan() {
        }

        @Override
        public void clearScanCache() {
        }

        @Override
        public void connect(
                QDevice device,
                ConnectParams params,
                ReconnectPolicy reconnectPolicy,
                ConnectSink sink
        ) {
            connectCalls++;
            connectSink = sink;
        }

        @Override
        public void disconnect(String mac) {
            disconnectCalls++;
        }

        @Override
        public void send(String mac, String json, Map<String, Object> attachments, SendSink sink) {
            sentCommands.add(json);
            sendSink = sink;
            sendSinks.put(mac, sink);
        }

        @Override
        public void abortSend(String mac) {
            abortCalls++;
        }

        @Override
        public void prepareForLargeTransfer(String mac, Runnable onReady) {
            onReady.run();
        }

        @Override
        public void setConcurrency(int n) {
            concurrency = n;
        }

        @Override
        public int concurrency() {
            return concurrency;
        }
    }
}
