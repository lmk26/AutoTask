/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry


import top.xjunz.tasker.R
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.BatteryCapacityChangedFilter
import top.xjunz.tasker.task.applet.criterion.BluetoothConnectedFilter
import top.xjunz.tasker.task.applet.criterion.BluetoothDisconnectedFilter
import top.xjunz.tasker.task.applet.criterion.EventFilter
import top.xjunz.tasker.task.applet.criterion.FileEventCriterion
import top.xjunz.tasker.task.applet.criterion.ManualTriggerFilter
import top.xjunz.tasker.task.applet.criterion.PkgEnteredFilter
import top.xjunz.tasker.task.applet.criterion.ToSpecifiedTimeFilter
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.applet.flow.ref.NotificationReferent
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * @author xjunz 2022/08/12
 */
class EventCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    private fun eventFilterOption(event: Int, label: Int) = appletOption(label) {
        EventFilter(event)
    }

    @AppletOrdinal(0x0000)
    val pkgEntered = eventFilterOption(Event.EVENT_ON_PACKAGE_ENTERED, R.string.on_package_entered)
        .withResult<ComponentInfoWrapper>(R.string.app_entered)
        .withResult<String>(R.string.pkg_name_of_app_entered)
        .withResult<String>(R.string.name_of_app_entered)

    @AppletOrdinal(0x0019)
    val specifiedPkgEntered = appletOption(R.string.on_specified_pkg_entered) {
        PkgEnteredFilter()
    }.withValueArgument<String>(
        R.string.specified_app, VariantArgType.TEXT_PACKAGE_NAME
    ).withResult<ComponentInfoWrapper>(R.string.app_entered)
        .withResult<String>(R.string.pkg_name_of_app_entered)
        .withResult<String>(R.string.name_of_app_entered)

    @AppletOrdinal(0x0001)
    val pkgExited = eventFilterOption(Event.EVENT_ON_PACKAGE_EXITED, R.string.on_package_left)
        .withResult<ComponentInfoWrapper>(R.string.app_left)
        .withResult<String>(R.string.pkg_name_of_app_exited)
        .withResult<String>(R.string.name_of_app_exited)

    @AppletOrdinal(0x0002)
    val contentChanged =
        eventFilterOption(Event.EVENT_ON_CONTENT_CHANGED, R.string.on_content_changed)
            .withResult<ComponentInfoWrapper>(R.string.current_app)

    @AppletOrdinal(0x0003)
    val notificationReceived =
        eventFilterOption(
            Event.EVENT_ON_NOTIFICATION_RECEIVED,
            R.string.on_status_bar_notification_received
        ).withResult<NotificationReferent>(R.string.notification_received)
            .withResult<String>(R.string.notification_content)
            .withResult<ComponentInfoWrapper>(R.string.notification_owner_app)
            .withResult<String>(R.string.notification_owner_app_name)

    @AppletOrdinal(0x0004)
    val toastReceived =
        eventFilterOption(Event.EVENT_ON_TOAST_RECEIVED, R.string.on_toast_notification_received)
            .withResult<NotificationReferent>(R.string.notification_received)
            .withResult<String>(R.string.notification_content)
            .withResult<ComponentInfoWrapper>(R.string.notification_owner_app)
            .withResult<String>(R.string.notification_owner_app_name)

    @AppletOrdinal(0x0005)
    val newWindow = eventFilterOption(Event.EVENT_ON_NEW_WINDOW, R.string.on_new_window)
        .withTitleModifier(R.string.tip_new_window)

    @AppletOrdinal(0x0006)
    val timeChanged = eventFilterOption(Event.EVENT_ON_TICK, R.string.on_tik_tok)
        .withTitleModifier(R.string.tip_on_tik_tok)

    @AppletOrdinal(0x0007)
    val fileCreated = appletOption(R.string.on_file_created) {
        FileEventCriterion(Event.EVENT_ON_FILE_CREATED)
    }.withValueArgument<String>(R.string.file_path, VariantArgType.TEXT_FILE_PATH)
        .withResult<String>(R.string.file_path, VariantArgType.TEXT_FILE_PATH)
        .shizukuOnly()

    @AppletOrdinal(0x0008)
    val fileDeleted = appletOption(R.string.on_file_deleted) {
        FileEventCriterion(Event.EVENT_ON_FILE_DELETED)
    }.withValueArgument<String>(R.string.file_path, VariantArgType.TEXT_FILE_PATH)
        .withResult<String>(R.string.file_path, VariantArgType.TEXT_FILE_PATH)
        .shizukuOnly()

    @AppletOrdinal(0x0009)
    val wifiConnected =
        eventFilterOption(Event.EVENT_ON_WIFI_CONNECTED, R.string.on_wifi_connected)
            .withResult<String>(R.string.connected_wifi_ssid)

    @AppletOrdinal(0x0010)
    val wifiDisconnected =
        eventFilterOption(Event.EVENT_ON_WIFI_DISCONNECTED, R.string.on_wifi_disconnected)
            .withResult<String>(R.string.disconnected_wifi_ssid)

    @AppletOrdinal(0X0011)
    val networkAvailable =
        eventFilterOption(Event.EVENT_ON_NETWORK_AVAILABLE, R.string.on_network_available)

    @AppletOrdinal(0X0012)
    val networkUnavailable =
        eventFilterOption(Event.EVENT_ON_NETWORK_UNAVAILABLE, R.string.on_network_unavailable)

    @AppletOrdinal(0X0013)
    val screenOn = eventFilterOption(Event.EVENT_ON_SCREEN_ON, R.string.on_screen_on)

    @AppletOrdinal(0X0014)
    val screenOff = eventFilterOption(Event.EVENT_ON_SCREEN_OFF, R.string.on_screen_off)

    @AppletOrdinal(0X0015)
    val keyguardDismissed =
        eventFilterOption(Event.EVENT_ON_KEYGUARD_DISMISSED, R.string.on_keyguard_dismissed)

    /**
     * 「当电池电量变化时」 — the option the closed-source original stores as
     * `0x0F/36557` (`"batteryCapacityChanged".hashCode() and 0xFFFF`).
     *
     * The field name is load-bearing: an imported `.xtsk` carries that raw id, and the importer
     * resolves it through `fieldName.hashCode() and 0xFFFF`, so this must stay
     * `batteryCapacityChanged`. (It used to be registered under a different name, which is why
     * imported battery rules could not resolve.)
     *
     * Argument layout copied from the original (`ma/q.batteryCapacityChanged`): index 0 is the
     * 电池电量 percentage, index 1 is the 变化方向 (`battery_capacity_change_directions`:
     * 任意 / 电量上升 / 电量下降). It declares three results — 当前电量 repeated once per
     * direction — because the original's describer picks one of them by the direction
     * (`变成%s` / `上升到%s` / `下降到%s`). All three share the name 当前电量, so a rule that
     * references the level keeps resolving whatever direction was stored.
     *
     * Not invertible: the original has no `not_` counterpart, and inverting an event gate would
     * additionally fire the task on every unrelated event.
     */
    @AppletOrdinal(0X0016)
    val batteryCapacityChanged = batteryCapacityChangedOption()

    /**
     * The option this build shipped before the layout above. Kept so tasks saved by
     * 1.6.9.15 or earlier keep their applet id (`"batteryChanged"`) and keep loading.
     *
     * Built by the same helper as [batteryCapacityChanged], so the two can never drift apart in
     * argument layout or behaviour; only the id (the field name) differs. An old task that stored
     * just the level therefore still runs, and the editor shows it under the same category.
     */
    @AppletOrdinal(0X0016)
    val batteryChanged = batteryCapacityChangedOption().also { it.isLegacyAlias = true }

    /**
     * Both battery options share this body: identical applet, identical argument indices, one
     * result per 变化方向 (see the doc comment on [batteryCapacityChanged]).
     */
    private fun batteryCapacityChangedOption() = appletOption(R.string.on_battery_changed) {
        BatteryCapacityChangedFilter()
    }.withValueArgument<Int>(
        R.string.batter_capacity, VariantArgType.INT_PERCENT
    ).withValueArgument<Int>(
        R.string.change_direction, VariantArgType.INT_BATTERY_CHANGE_DIRECTION
    ).withResult<Int>(R.string.current_capacity)
        .withResult<Int>(R.string.current_capacity)
        .withResult<Int>(R.string.current_capacity)
        .withValuesDescriber { _, values ->
            // Mirrors the original's describer: the direction selects which result slot the
            // editor describes. A task that stored only the level (written by an older build of
            // this app) has no direction and falls back to 任意.
            val level = values[0]
            if (level == null) {
                null
            } else {
                when (BatteryCapacityChangedFilter.parseDirection(values[1])) {
                    BatteryCapacityChangedFilter.DIRECTION_UP ->
                        R.string.format_up_to.format(level)
                    BatteryCapacityChangedFilter.DIRECTION_DOWN ->
                        R.string.format_down_to.format(level)
                    else -> R.string.format_change_to.format(level)
                }
            }
        }

    @AppletOrdinal(0X0017)
    val packageAdded =
        eventFilterOption(Event.EVENT_ON_PACKAGE_ADDED, R.string.on_package_added)
            .withResult<String>(R.string.added_package_name)

    @AppletOrdinal(0X0018)
    val packageRemoved =
        eventFilterOption(Event.EVENT_ON_PACKAGE_REMOVED, R.string.on_package_removed)
            .withResult<String>(R.string.removed_package_name)

    @AppletOrdinal(0x001A)
    val specifiedBluetoothConnected = appletOption(R.string.on_bluetooth_connected) {
        BluetoothConnectedFilter()
    }.withValueArgument<String>(
        R.string.specified_bluetooth_device
    ).withResult<String>(R.string.bluetooth_device_name)

    @AppletOrdinal(0x001D)
    val specifiedBluetoothDisconnected = appletOption(R.string.on_bluetooth_disconnected) {
        BluetoothDisconnectedFilter()
    }.withValueArgument<String>(
        R.string.specified_bluetooth_device
    ).withResult<String>(R.string.bluetooth_device_name)

    @AppletOrdinal(0x001B)
    val keyguardLocked =
        eventFilterOption(Event.EVENT_ON_KEYGUARD_LOCKED, R.string.on_keyguard_locked)

    @AppletOrdinal(0x001C)
    val powerConnected =
        eventFilterOption(Event.EVENT_ON_POWER_CONNECTED, R.string.on_power_connected)

    @AppletOrdinal(0x001E)
    val powerDisconnected =
        eventFilterOption(Event.EVENT_ON_POWER_DISCONNECTED, R.string.on_power_disconnected)

    @AppletOrdinal(0x001F)
    val anyBluetoothConnected = eventFilterOption(
        Event.EVENT_ON_BLUETOOTH_ANY_CONNECTED, R.string.on_any_bluetooth_connected
    ).withResult<String>(R.string.bluetooth_device_name)

    @AppletOrdinal(0x0020)
    val anyBluetoothDisconnected = eventFilterOption(
        Event.EVENT_ON_BLUETOOTH_ANY_DISCONNECTED, R.string.on_any_bluetooth_disconnected
    ).withResult<String>(R.string.bluetooth_device_name)

    /*
     * A 分支（1.4.7r56）自带的两个蓝牙事件。字段名必须原样保留：appletId 由字段名
     * hashCode 决定，改名会让已保存的任务 JSON 解析失败。事件号改指向 B 的
     * “任意蓝牙连/断”，语义与 A 原来的 BluetoothEventDispatcher 一致，
     * 只是派发改由 SystemEventDispatcher 完成。
     */
    @AppletOrdinal(0x0030)
    val bluetoothConnected =
        eventFilterOption(Event.EVENT_ON_BLUETOOTH_ANY_CONNECTED, R.string.on_bluetooth_connected)
            .withResult<String>(R.string.connected_bluetooth_device_name)

    @AppletOrdinal(0x0031)
    val bluetoothDisconnected = eventFilterOption(
        Event.EVENT_ON_BLUETOOTH_ANY_DISCONNECTED, R.string.on_bluetooth_disconnected
    ).withResult<String>(R.string.disconnected_bluetooth_device_name)

    @AppletOrdinal(0x0021)
    val toSpecifiedTime = appletOption(R.string.format_to_specified_time) {
        ToSpecifiedTimeFilter()
    }.withValueArgument<Int>(
        R.string.specified_time, VariantArgType.INT_TIME_OF_DAY
    ).hasCompositeTitle()

    @AppletOrdinal(0x0023)
    val manualTrigger = appletOption(R.string.manual_trigger) {
        ManualTriggerFilter()
    }.withValueArgument<String>(
        R.string.specified_app, VariantArgType.TEXT_OPTIONAL_PACKAGE
    ).withResult<ComponentInfoWrapper>(R.string.app_entered)
        .withResult<String>(R.string.pkg_name_of_app_entered)
        .withResult<String>(R.string.name_of_app_entered)
        .withHelperText(R.string.tip_manual_trigger)

    /* @AppletOrdinal(0x0005)
     val primaryClipChanged =
         eventFilterOption(Event.EVENT_ON_PRIMARY_CLIP_CHANGED, R.string.on_primary_clip_changed)
             .withResult<String>(R.string.current_primary_clip_text)*/
}