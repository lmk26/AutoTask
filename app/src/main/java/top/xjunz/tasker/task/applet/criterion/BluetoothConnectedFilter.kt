/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.bridge.BluetoothLinkDecision
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.event.SystemEventDispatcher

/**
 * 「当连接指定蓝牙时」—— 指定设备（名称或 MAC）的 ACL 链路建立时触发。
 *
 * 事件链路说明（A7 排查结论，逐项核对过）：
 *
 *  1. **生产者在 App 进程，不在自动化进程。** manifest 里
 *     `.task.event.BluetoothLinkReceiver` 静态注册，收 `ACL_CONNECTED` 后经 binder
 *     转发到 [top.xjunz.tasker.service.ShizukuAutomatorService.onBluetoothDeviceConnected]，
 *     由后者派发本事件。特权进程自己注册动态广播会抛
 *     `SecurityException: Unable to find app for caller`（Android 17 实测）。
 *  2. **事件号一致，没有被收窄掉。**
 *     [top.xjunz.tasker.task.applet.option.registry.EventCriterionRegistry] 注册的
 *     `specifiedBluetoothConnected`（0x001A）用的就是这个判据，
 *     派发号 [Event.EVENT_ON_BLUETOOTH_CONNECTED]（21）与
 *     `ShizukuAutomatorService` / [SystemEventDispatcher] 派发的号完全相同；
 *     [top.xjunz.tasker.task.runtime.TaskPackageInterest.collectRequiredEventTypes]
 *     也对本类显式收集同一个号。
 *  3. 因此「事件不生效」不是号不对，而是**转发链路可能没建立**。这条链路的可用性
 *     靠 [top.xjunz.tasker.task.event.BluetoothLinkReceiver] 里的 binder 判空 +
 *     文件兜底，以及 [SystemEventDispatcher] 那条（万一动态广播能注册时的）同号派发
 *     兜底。两侧任一生效即可触发。
 *
 * 与「当前是否连着」的区别：那是条件型判据
 * （[BluetoothConnectedNameCriterion]，已改成纯 binder 主动查询）；
 * 本类是**事件型触发器**，语义是「事件发生的那一刻」。
 *
 * @author xjunz 2024/02/01
 */
class BluetoothConnectedFilter : Applet() {

    override var relation: Int = REL_OR

    /**
     * 显式声明消费的事件号，让 `TaskPackageInterest` 不必走 `isEventGate` 的兜底分支。
     *
     * 那条兜底分支会**放弃**类型过滤（返回 false → requiredTypes 为 null → 任务被所有
     * 事件唤醒），显式声明后任务只会被蓝牙连接事件唤醒。
     */
    override val declaredEventType: Int
        get() = Event.EVENT_ON_BLUETOOTH_CONNECTED

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == Event.EVENT_ON_BLUETOOTH_CONNECTED
        } ?: return AppletResult.EMPTY_FAILURE
        val target = values.values.firstOrNull()?.toString()?.trim()
        if (target.isNullOrBlank()) return AppletResult.EMPTY_FAILURE
        val name = runCatching {
            hit.getExtra<String>(SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME)
        }.getOrNull()
        val address = runCatching {
            hit.getExtra<String>(SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS)
        }.getOrNull()
        // 事件载荷合成一份单元素快照，复用与条件型判据相同的匹配口径
        // （名称忽略大小写、MAC 规范化）：两处口径必须一致，否则会出现
        // 「条件说不连、触发器却触发了」这种自相矛盾。
        val snapshot = BluetoothLinkDecision.Snapshot(
            names = name?.takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet(),
            addresses = address?.takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet()
        )
        return AppletResult.emptyResult(BluetoothLinkDecision.matches(snapshot, target))
    }
}
