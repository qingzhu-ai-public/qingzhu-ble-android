package com.qingzhu.ble.sdk.core.pool;

import com.qingzhu.ble.sdk.core.connect.GattClient;
import com.qingzhu.ble.sdk.core.connect.GattClientFactory;
import com.qingzhu.ble.sdk.core.device.QDevice;
import com.qingzhu.ble.sdk.core.protocol.ProtocolPlugin;
import com.qingzhu.ble.sdk.core.protocol.ProtocolRegistry;
import com.qingzhu.ble.sdk.core.protocol.ProtocolType;
import com.qingzhu.ble.sdk.core.scan.Recognizer;
import com.qingzhu.ble.sdk.core.scan.ScanCache;
import com.qingzhu.ble.sdk.core.session.Session;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class ConnectionPoolReleaseTest {
    private static final ProtocolType TYPE = ProtocolType.of("release-test");
    private final ConnectionPool pool = ConnectionPool.defaultPool();
    private final QDevice device = new QDevice("AA:00:00:00:00:01", "release-test", -55, TYPE);
    private final CountDownLatch firstConnect = new CountDownLatch(1);
    private final CountDownLatch unexpectedConnect = new CountDownLatch(1);
    private final AtomicInteger starts = new AtomicInteger();
    private final AtomicReference<GattClient.GattCallback> connectCallback = new AtomicReference<>();

    @Before
    public void setUp() {
        ProtocolRegistry.register(new ProtocolPlugin() {
            @Override public ProtocolType protocolType() { return TYPE; }
            @Override public Recognizer recognizer() { return null; }
        });
        ScanCache.getInstance().update(device);
        GattClientFactory.setProvider(address -> (GattClient) Proxy.newProxyInstance(
                GattClient.class.getClassLoader(), new Class<?>[]{GattClient.class}, (proxy, method, args) -> {
                    if ("connect".equals(method.getName())) {
                        connectCallback.set((GattClient.GattCallback) args[0]);
                        if (starts.incrementAndGet() == 1) {
                            firstConnect.countDown();
                        } else {
                            unexpectedConnect.countDown();
                        }
                    } else if ("disconnect".equals(method.getName())) {
                        failPendingConnect();
                        if (args[0] != null) {
                            ((GattClient.ClosedCallback) args[0]).onClosed();
                        }
                    } else {
                        throw new AssertionError(method.getName());
                    }
                    return null;
                }));
    }

    @After
    public void tearDown() {
        pool.release(device.getMac());
        ScanCache.getInstance().remove(device.getStableId());
        GattClientFactory.setProvider(null);
    }

    @Test
    public void releaseDuringConnectDoesNotRetryFailureFromClosingGatt() throws Exception {
        connect();
        pool.release(device.getMac());
        assertNoRetry();
    }

    @Test
    public void releaseDuringBackoffInvalidatesTheAlreadyScheduledRetry() throws Exception {
        connect();
        failPendingConnect();
        pool.release(device.getMac());
        assertNoRetry();
    }

    @Test
    public void loweringConnectConcurrencyReclaimsIdlePermits() throws Exception {
        QDevice waitingDevice = new QDevice("AA:00:00:00:00:02", "waiting-test", -55, TYPE);
        ScanCache.getInstance().update(waitingDevice);
        try {
            pool.setConnectConcurrency(4);
            pool.setConnectConcurrency(1);
            connect();
            pool.requestConnect(waitingDevice, unusedListener());
            assertFalse(unexpectedConnect.await(500, TimeUnit.MILLISECONDS));
            assertEquals(1, starts.get());

            pool.setConnectConcurrency(2);
            assertTrue(unexpectedConnect.await(3, TimeUnit.SECONDS));
        } finally {
            pool.release(waitingDevice.getMac());
            ScanCache.getInstance().remove(waitingDevice.getStableId());
        }
    }

    private void connect() throws InterruptedException {
        pool.requestConnect(device, unusedListener());
        assertTrue(firstConnect.await(3, TimeUnit.SECONDS));
    }

    private PoolConnectListener unusedListener() {
        return new PoolConnectListener() {
            @Override public void onConnected(Session session) { fail("unexpected connection"); }
            @Override public void onFailed(String mac, int code, String message) { }
        };
    }

    private void failPendingConnect() {
        GattClient.GattCallback callback = connectCallback.getAndSet(null);
        if (callback != null) {
            callback.onResult(false, 133, "GATT disconnected");
        }
    }

    private void assertNoRetry() throws InterruptedException {
        assertFalse(unexpectedConnect.await(3, TimeUnit.SECONDS));
        assertEquals(1, starts.get());
        assertEquals(0, pool.getActiveCount());
    }
}
