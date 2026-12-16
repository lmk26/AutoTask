/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.applet.flow.ref.NotificationReferent
import top.xjunz.tasker.task.event.ClipboardEventDispatcher
import top.xjunz.tasker.task.event.NetworkEventDispatcher
import top.xjunz.tasker.task.event.SystemEventDispatcher

/**
 * Matches the configured event by looking for **that event** in the runtime's batch.
 *
 * 「进入应用程序时」(`EVENT_ON_PACKAGE_ENTERED`) used to consult the task's live foreground-entry
 * memory instead, to work around ROMs that never emit a package-enter event (the OnePlus camera).
 * That made it fire on wake-ups that carried no real entry — a task on the Douyin volume rule ran
 * 726 times off 4 genuine entries, because every window change while Douyin stayed foreground was
 * re-read as a fresh entry. The closed-source original only ever matched the real event, so this
 * restores that contract: an entry means an entry.
 *
 * A ROM that emits no package-enter events is served by 「当处于指定应用内时」
 * ([PkgEnteredFilter]), which is the option that is deliberately state-based.
 *
 * @author xjunz 2022/08/25
 */
class EventFilter(val eventType: Int) : Applet() {

    /**
     * An unmatched event filter means the task did not trigger — not a real
     * execution failure — so its detailed log is suppressed (see [XTask.launch]).
     */
    override val isEventGate: Boolean get() = true

    override val requiresForegroundEntryObservation: Boolean
        get() = eventType == Event.EVENT_ON_PACKAGE_ENTERED

    override suspend fun prepareRuntime(runtime: TaskRuntime) {
        if (requiresForegroundEntryObservation) runtime.observeForegroundEntry()
    }

    @Deprecated("Only for compatibility use.")
    override val isValueInnate: Boolean = true

    override var relation: Int = REL_OR

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == eventType
        }
        return if (hit == null) {
            AppletResult.EMPTY_FAILURE
        } else {
            when (hit.type) {
                Event.EVENT_ON_PACKAGE_ENTERED -> {
                    // The batch carries a real entry: report the package that actually entered.
                    // (Live foreground is only consulted to enrich the activity name; it must
                    // never turn "no entry event" into an entry.)
                    val live = runtime.observeForegroundEntry().liveForeground()
                    val wrapped = if (live != null && live.packageName == hit.componentInfo.packageName) {
                        live.asComponentInfoWrapper()
                    } else {
                        ComponentInfoWrapper.wrap(hit.componentInfo)
                    }
                    wrapped.asResult()
                }

                Event.EVENT_ON_CONTENT_CHANGED -> {
                    val live = runtime.observeForegroundEntry().liveForeground()
                    (live?.asComponentInfoWrapper() ?: ComponentInfoWrapper.wrap(hit.componentInfo)).asResult()
                }

                Event.EVENT_ON_NOTIFICATION_RECEIVED, Event.EVENT_ON_TOAST_RECEIVED -> {
                    NotificationReferent(ComponentInfoWrapper.wrap(hit.componentInfo)).asResult()
                }

                Event.EVENT_ON_PRIMARY_CLIP_CHANGED -> {
                    AppletResult.succeeded(hit.getExtra(ClipboardEventDispatcher.EXTRA_PRIMARY_CLIP_TEXT))
                }

                Event.EVENT_ON_TICK -> AppletResult.EMPTY_SUCCESS

                Event.EVENT_ON_WIFI_CONNECTED, Event.EVENT_ON_WIFI_DISCONNECTED -> {
                    AppletResult.succeeded(hit.getExtra(NetworkEventDispatcher.EXTRA_WIFI_SSID))
                }

                Event.EVENT_ON_BATTERY_CHANGED -> {
                    AppletResult.succeeded(hit.getExtra(SystemEventDispatcher.EXTRA_BATTERY_LEVEL))
                }

                Event.EVENT_ON_PACKAGE_ADDED, Event.EVENT_ON_PACKAGE_REMOVED -> {
                    AppletResult.succeeded(hit.getExtra(SystemEventDispatcher.EXTRA_PACKAGE_NAME))
                }

                Event.EVENT_ON_BLUETOOTH_ANY_CONNECTED, Event.EVENT_ON_BLUETOOTH_ANY_DISCONNECTED -> {
                    AppletResult.succeeded(
                        hit.getExtra(SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME)
                    )
                }

                Event.EVENT_ON_SCREEN_ON, Event.EVENT_ON_SCREEN_OFF,
                Event.EVENT_ON_KEYGUARD_DISMISSED, Event.EVENT_ON_KEYGUARD_LOCKED,
                Event.EVENT_ON_POWER_CONNECTED, Event.EVENT_ON_POWER_DISCONNECTED ->
                    AppletResult.EMPTY_SUCCESS

                else -> ComponentInfoWrapper.wrap(hit.componentInfo).asResult()
            }
        }
    }

}