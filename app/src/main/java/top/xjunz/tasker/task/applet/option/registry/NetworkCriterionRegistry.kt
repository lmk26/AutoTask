/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.ConnectivityManagerBridge
import top.xjunz.tasker.engine.applet.criterion.booleanCriterion
import top.xjunz.tasker.engine.applet.criterion.unaryEqualCriterion
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.BluetoothAnyConnectedCriterion
import top.xjunz.tasker.task.applet.criterion.BluetoothConnectedNameCriterion
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * The criterion registry of the "connection status" category, which covers both network
 * connectivity and bluetooth connections.
 *
 * @author xjunz 2023/10/13
 */
class NetworkCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    @AppletOrdinal(0x0001)
    val isNetworkActive = invertibleAppletOption(R.string.is_network_available) {
        booleanCriterion {
            ConnectivityManagerBridge.isNetworkAvailable
        }
    }

    @AppletOrdinal(0x0002)
    val isWifiNetwork = invertibleAppletOption(R.string.is_wifi_network) {
        booleanCriterion {
            ConnectivityManagerBridge.isWifi
        }
    }

    @AppletOrdinal(0x0003)
    val isCellularNetwork = invertibleAppletOption(R.string.is_cellular_network) {
        booleanCriterion {
            ConnectivityManagerBridge.isCellular
        }
    }

    @AppletOrdinal(0x0004)
    val currentWifiSsidIs = invertibleAppletOption(R.string.current_wifi_ssid_is) {
        unaryEqualCriterion {
            ConnectivityManagerBridge.getCurrentConnectedWifiSSID()
        }
    }.withAnonymousSingleValueArgument<String>().shizukuOnly()

    /**
     * 「已连接蓝牙设备」/「未连接蓝牙设备」—— 极性感知的**三态**判据。
     *
     * ## 为什么这里必须换成 [BluetoothAnyConnectedCriterion]
     *
     * 这是 2.2 在 v1.6.9.26 真机上**仍然不生效**的真正原因（2026-12-13 定性）：
     *
     * 本 App 有**两个**都带蓝牙选项的注册表，它们的标题只差一个「到」字：
     *
     * ```
     * ConnectionCriterionRegistry (0x19, 分类「连接状态」)
     *   any_bluetooth_device_connected      = 已连接**到**蓝牙设备
     *   connected_bluetooth_device_name_is  = 当前连接**到**蓝牙设备：
     *
     * NetworkCriterionRegistry    (0x17, 分类「网络状态」)   ← 用户点的是这个
     *   is_bluetooth_connected              = 已连接蓝牙设备
     *   current_bluetooth_device_name_is    = 当前连接的蓝牙设备名称是
     * ```
     *
     * 上一轮把 `ConnectionCriterionRegistry` 改成了三态判据，但用户实际点的是
     * **「网络状态」分类下**的那一对，而这两个选项当时（至今）仍是
     * `booleanCriterion { BluetoothManagerBridge.isBluetoothConnected }`（已删除）。
     * 也就是说：**改对了实现，改错了注册点**。
     *
     * 证据（真机 trace.log 2026-12-13 07:39，v1.6.9.26 / Privilege）：
     *  - `BluetoothLinkQuery:` 命中 **0** 次 —— 新的三态查询路径**从未被执行**；
     *  - 但 `BluetoothLinkReceiver: linked ROSE BudsFeel MK2 (84:1E:1A:04:A2:78)`
     *    出现了 —— App 进程能读到设备，特权进程的日志也能落进这个文件；
     *  - 本文件 mtime 仍是 2026-10-23（上一轮根本没碰过它）。
     *
     * ## 原实现的两条致命错误（都在这条链路上）
     *
     * 1. **空集合并不可信**：`BluetoothManagerBridge.getConnectedDevices()` 依赖
     *    `adapter.getProfileProxy` 建立的**异步**代理（`ensureProxies()` 之后立刻读
     *    `proxies.size`，第一次必然为 0）。代理没就绪 → 空列表 → 被当成
     *    「确认一台都没连」→「已连接」恒 false。而本选项**可取反**，于是
     *    「未连接蓝牙设备」恒 **true** —— 正是用户截图里那个每秒震动的任务。
     * 2. **`checkSelfPermission` 被当成能力闸门**：特权进程里 uid=shell(2000)，
     *    这个自检看到的不是真实调用能力。上一轮已在
     *    [top.xjunz.tasker.bridge.BluetoothLinkQuery] 里把它降级为「只用于诊断」，
     *    但这里仍在用它提前 `return false`。
     *
     * 全部改由 [BluetoothAnyConnectedCriterion] 承担：它走主动查询（
     * `getProfileConnectionState` + `bondedDevices` + 逐台 `getConnectionState`），
     * 查询不到时**两个极性都不成立**，与 [top.xjunz.tasker.task.applet.criterion.KeyguardLockedCriterion]
     * 的先例一致。
     */
    @AppletOrdinal(0x0005)
    val isBluetoothConnected = invertibleAppletOption(R.string.is_bluetooth_connected) {
        BluetoothAnyConnectedCriterion()
    }

    /**
     * 「当前连接的蓝牙设备名称是」—— 极性感知的三态判据。
     *
     * 与上面同一条链路（0x0006），原来的
     * `unaryEqualCriterion { BluetoothManagerBridge.getPrimaryConnectedDeviceName() }`
     * 有两个独立缺陷：
     *
     * 1. **null 不等于「没连」**：`equalCriterion` 算的是 `actual == value`，
     *    查询失败时 `actual` 是 `null`，于是只有 `value` 也是 null 才成立 —— 对
     *    正常的设备名配置它恒 false；更糟的是**反相之后恒 true**（用户看到的现象）。
     * 2. **只取「第一台」**：`getPrimaryConnectedDeviceName()` 只返回第一台，
     *    多台设备连着时（耳机 + 手环）会漏判。
     *
     * 换成 [BluetoothConnectedNameCriterion]：名称忽略大小写、MAC 规范化后
     * 在**全部**已连接设备里匹配，并且区分「读过但没匹配上」与「根本读不到」。
     *
     * 参数类型用 [VariantArgType.TEXT_BLUETOOTH_NAME]：底层就是 `ARG_TYPE_TEXT`，
     * 序列化形状与原来的普通文本参数**完全一致**，已保存的任务 JSON 不受影响，
     * 但参数编辑器会走「已配对设备下拉」分支（2.2.1）。
     */
    @AppletOrdinal(0x0006)
    val currentBluetoothDeviceNameIs =
        invertibleAppletOption(R.string.current_bluetooth_device_name_is) {
            BluetoothConnectedNameCriterion()
        }.withValueArgument<String>(
            R.string.bluetooth_device_name,
            VariantArgType.TEXT_BLUETOOTH_NAME
        ).withSingleValueDescriber<String> { it }
}
