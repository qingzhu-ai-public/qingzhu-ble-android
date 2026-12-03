// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Qingzhu BLE SDK contributors

package com.qingzhu.ble.sdk.core.settings;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 地址新鲜度策略（按协议配置）。
 *
 * <p>连接前的"地址新鲜度闸门"（要求设备在阈值时间内被扫到过才允许用缓存地址连接）
 * 按协议逐个配置阈值：
 * <ul>
 *   <li>阈值 &le; 0（默认）：可使用最近一次缓存的地址，适合固定地址协议。</li>
 *   <li>阈值 &gt; 0：连接前要求缓存地址在指定时间内被扫到过，适合地址会轮换的协议。</li>
 * </ul>
 *
 * <p>协议接入方 / 上层 SDK 通过 {@link #setThreshold} 声明；未配置的协议一律默认不要求。
 */
public final class AddressFreshnessPolicy {

    /** 协议 id -> 新鲜度阈值（ms）；&le;0 表示不要求新鲜 */
    private static final Map<String, Long> THRESHOLD_BY_PROTOCOL = new ConcurrentHashMap<>();

    private AddressFreshnessPolicy() {
    }

    /** 配置某协议的地址新鲜度阈值（ms）；0 或负数 = 不要求（该协议地址稳定） */
    public static void setThreshold(String protocolId, long thresholdMs) {
        if (protocolId == null || protocolId.trim().isEmpty()) {
            return;
        }
        THRESHOLD_BY_PROTOCOL.put(protocolId.trim().toLowerCase(), thresholdMs);
    }

    /** 查询某协议的新鲜度阈值；未配置返回 0（不要求新鲜） */
    public static long getThreshold(String protocolId) {
        if (protocolId == null) {
            return 0;
        }
        Long v = THRESHOLD_BY_PROTOCOL.get(protocolId.trim().toLowerCase());
        return v != null ? v : 0;
    }
}
