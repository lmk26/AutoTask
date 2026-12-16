/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.BluetoothAnyConnectedCriterion
import top.xjunz.tasker.task.applet.criterion.BluetoothConnectedNameCriterion
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * Connection state criteria: bluetooth devices etc.
 *
 * 修复说明（2026-12-12）：本注册表里的两个判据以前只读
 * [top.xjunz.tasker.task.event.BluetoothConnectionCache] 的广播缓存，而那份缓存在
 * Android 17 的 Shizuku 特权进程里不会更新（收不到广播投递，manifest 静态接收器要经
 * binder 转发）。现在缓存每次访问都先做主动系统查询（纯 binder 调用），查询不到才回退
 * 广播缓存，所以这两个判据**不再依赖任何广播**，也不需要额外重试或短周期兜底。
 *
 * 两个判据都改成了**极性感知的三态**实现（不再是 `booleanCriterion`）：查询失败时
 * 「已连接」和「未连接」**都**不成立，避免「未连接」在读不到数据时恒为 true。
 */
class ConnectionCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray =
        intArrayOf(R.string.connection_criteria)

    /**
     * 「已连接到蓝牙设备」。
     *
     * **必须**用 [BluetoothAnyConnectedCriterion] 而不是 `booleanCriterion { ... }`：
     * 后者只能返回 `Boolean`，表达不了「读不到」这第三个状态。而这个选项是
     * **可反相**的（同一个类同时承载「未连接蓝牙设备」），两态实现会让
     * 「未连接」在查询失败时恒为 true —— 用户 2026-12-12 的截图就是这个：
     * 蓝牙明明连着，任务却在「如果 未连接蓝牙设备」下每秒触发一次。
     *
     * 新判据的三态语义（照 [KeyguardLockedCriterion] 的先例）：读不到且无缓存时，
     * **两个极性都判不成立**。
     */
    @AppletOrdinal(0x0000)
    val anyBluetoothConnected = invertibleAppletOption(R.string.any_bluetooth_device_connected) {
        BluetoothAnyConnectedCriterion()
    }

    @AppletOrdinal(0x0001)
    val connectedBluetoothNameIs = appletOption(R.string.connected_bluetooth_device_name_is) {
        BluetoothConnectedNameCriterion()
    }.withValueArgument<String>(
        R.string.bluetooth_device_name,
        // 让参数编辑器走专门的「已配对设备下拉」分支（见 ArgumentsEditorDialog）。
        // TEXT_BLUETOOTH_NAME 是一个 ARG_TYPE_TEXT，序列化形状与默认的字符串参数
        // 完全一致，因此已保存的任务 JSON 不受影响。
        VariantArgType.TEXT_BLUETOOTH_NAME
    )
        .withSingleValueDescriber<String> {
            R.string.format_connected_bluetooth_name.format(it.foreColored())
        }
}