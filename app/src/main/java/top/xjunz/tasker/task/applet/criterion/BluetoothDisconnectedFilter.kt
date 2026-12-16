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
 * 「当断开指定蓝牙时」—— 指定设备（名称或 MAC）的 ACL 链路断开时触发。
 *
 * 与 [BluetoothConnectedFilter] 成对：消费 [Event.EVENT_ON_BLUETOOTH_DISCONNECTED]（23）。
 * 生产者同样是 App 进程里 manifest 静态注册的
 * [top.xjunz.tasker.task.event.BluetoothLinkReceiver]，
 * 经 binder 转发到
 * [top.xjunz.tasker.service.ShizukuAutomatorService.onBluetoothDeviceDisconnected]。
 *
 * **这条链路本来就通**——这正是用户说「需要手动断开再连接才生效」的原因：
 * 断开事件能到达（它只是清缓存，不依赖读新状态），连接事件到达后读到的却可能是
 * 过期快照，所以看起来只有断开那一下有效。A7 的修复在「连接后读到的值」这一侧
 * （见 [top.xjunz.tasker.task.event.BluetoothConnectionCache]），不在派发侧。
 *
 * @author xjunz 2024/02/01
 */
class BluetoothDisconnectedFilter : Applet() {

    override var relation: Int = REL_OR

    /**
     * 同 [BluetoothConnectedFilter]：显式声明消费的事件号，
     * 避免 `TaskPackageInterest` 的 `isEventGate` 兜底分支放弃类型过滤。
     */
    override val declaredEventType: Int
        get() = Event.EVENT_ON_BLUETOOTH_DISCONNECTED

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == Event.EVENT_ON_BLUETOOTH_DISCONNECTED
        } ?: return AppletResult.EMPTY_FAILURE
        val target = values.values.firstOrNull()?.toString()?.trim()
        if (target.isNullOrBlank()) return AppletResult.EMPTY_FAILURE
        val name = runCatching {
            hit.getExtra<String>(SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME)
        }.getOrNull()
        val address = runCatching {
            hit.getExtra<String>(SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS)
        }.getOrNull()
        val snapshot = BluetoothLinkDecision.Snapshot(
            names = name?.takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet(),
            addresses = address?.takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet()
        )
        return AppletResult.emptyResult(BluetoothLinkDecision.matches(snapshot, target))
    }
}
