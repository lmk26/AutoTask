/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.runtime

import android.util.SparseArray
import androidx.core.util.forEach
import top.xjunz.shared.ktx.casted

/**
 * @author xjunz 2022/10/30
 */
class Event private constructor(
    private var _type: Int,
    pkgName: String? = null,
    actName: String? = null,
    paneTitle: String? = null,
    /**
     * When this event was produced, in [android.os.SystemClock.uptimeMillis] time base.
     *
     * `0` means *unknown* — the conservative default keeping every producer that does not
     * stamp its events (system broadcasts, ticks, manual triggers, legacy callers) working
     * exactly as before. Consumers must treat `0` as "never stale" and never drop such an
     * event based on age.
     *
     * It is deliberately **not** part of [equals]/[hashCode]: those feed
     * [top.xjunz.tasker.engine.task.XTask.isOverheat]'s argument hash, and folding a
     * per-instance clock value in would make every batch look different and silently
     * disable the runaway protection.
     */
    val timestamp: Long = 0L
) {

    val type get() = _type

    val componentInfo = ComponentInfo().also {
        it.packageName = pkgName
        it.activityName = actName
        it.paneTitle = paneTitle
    }

    private val extras by lazy { SparseArray<Any>() }

    companion object {
        /**
         * The undefined event. Does not match any event even itself.
         */
        const val EVENT_UNDEFINED = -1

        /**
         * The event when a new package is entered. Always be accompanied with [EVENT_ON_PACKAGE_EXITED].
         */
        const val EVENT_ON_PACKAGE_ENTERED = 1

        /**
         * The event when the current package is left. Always be accompanied with [EVENT_ON_PACKAGE_ENTERED].
         */
        const val EVENT_ON_PACKAGE_EXITED = 2

        /**
         * The event when any content is changed in current window.
         */
        const val EVENT_ON_CONTENT_CHANGED = 3

        /**
         * When a status bar notification is received.
         */
        const val EVENT_ON_NOTIFICATION_RECEIVED = 4

        const val EVENT_ON_NEW_WINDOW = 5

        const val EVENT_ON_PRIMARY_CLIP_CHANGED = 6

        const val EVENT_ON_TICK = 7

        const val EVENT_ON_TOAST_RECEIVED = 8

        const val EVENT_ON_FILE_CREATED = 9

        const val EVENT_ON_FILE_DELETED = 10

        const val EVENT_ON_WIFI_CONNECTED = 11

        const val EVENT_ON_WIFI_DISCONNECTED = 12

        const val EVENT_ON_NETWORK_AVAILABLE = 13

        const val EVENT_ON_NETWORK_UNAVAILABLE = 14

        const val EVENT_ON_SCREEN_ON = 15

        const val EVENT_ON_SCREEN_OFF = 16

        const val EVENT_ON_KEYGUARD_DISMISSED = 17

        const val EVENT_ON_BATTERY_CHANGED = 18

        const val EVENT_ON_PACKAGE_ADDED = 19

        const val EVENT_ON_PACKAGE_REMOVED = 20

        /**
         * The event when a Bluetooth device is connected (ACL link up).
         */
        const val EVENT_ON_BLUETOOTH_CONNECTED = 21

        /**
         * The event when a Bluetooth device disconnects (ACL link down).
         */
        const val EVENT_ON_BLUETOOTH_DISCONNECTED = 23

        /**
         * The event when the device is locked (keyguard shown).
         */
        const val EVENT_ON_KEYGUARD_LOCKED = 24

        /**
         * The event when the device starts charging.
         */
        const val EVENT_ON_POWER_CONNECTED = 25

        /**
         * The event when the device stops charging.
         */
        const val EVENT_ON_POWER_DISCONNECTED = 26

        /**
         * The event when any Bluetooth device is connected (ACL link up).
         */
        const val EVENT_ON_BLUETOOTH_ANY_CONNECTED = 27

        /**
         * The event when any Bluetooth device disconnects (ACL link down).
         */
        const val EVENT_ON_BLUETOOTH_ANY_DISCONNECTED = 28

        /**
         * The event fired when the user taps the manual-trigger bubble
         * while inside the configured app.
         */
        const val EVENT_ON_MANUAL_TRIGGER = 29

        /**
         * Extra key for the task checksum that triggered this event.
         * Used to route manual-trigger events to a specific task.
         */
        const val EXTRA_TASK_ID = 1001

        /**
         * @param timestamp when the event was produced, in [android.os.SystemClock.uptimeMillis]
         *        time base, or `0` (default) when unknown. Unknown events are never treated as
         *        stale by consumers.
         */
        fun obtain(
            eventType: Int,
            pkgName: String? = null,
            actName: String? = null,
            paneTitle: String? = null,
            timestamp: Long = 0L
        ): Event {
            return Event(eventType, pkgName, actName, paneTitle, timestamp)
        }
    }

    fun <V> getExtra(key: Int): V {
        return extras[key].casted()
    }

    override fun toString(): String {
        val typeName = when (type) {
            EVENT_ON_CONTENT_CHANGED -> "contentChanged"
            EVENT_ON_PACKAGE_ENTERED -> "pkgEntered"
            EVENT_ON_PACKAGE_EXITED -> "pkgExited"
            EVENT_ON_NOTIFICATION_RECEIVED -> "statusBarNotificationReceived"
            EVENT_ON_NEW_WINDOW -> "newWindow"
            EVENT_ON_PRIMARY_CLIP_CHANGED -> "primaryClipChanged"
            EVENT_ON_TICK -> "tick"
            EVENT_ON_TOAST_RECEIVED -> "toastNotificationReceived"
            EVENT_ON_SCREEN_ON -> "screenOn"
            EVENT_ON_SCREEN_OFF -> "screenOff"
            EVENT_ON_KEYGUARD_DISMISSED -> "keyguardDismissed"
            EVENT_ON_BATTERY_CHANGED -> "batteryChanged"
            EVENT_ON_PACKAGE_ADDED -> "packageAdded"
            EVENT_ON_PACKAGE_REMOVED -> "packageRemoved"
            EVENT_ON_BLUETOOTH_CONNECTED -> "bluetoothConnected"
            EVENT_ON_BLUETOOTH_DISCONNECTED -> "bluetoothDisconnected"
            EVENT_ON_KEYGUARD_LOCKED -> "keyguardLocked"
            EVENT_ON_POWER_CONNECTED -> "powerConnected"
            EVENT_ON_POWER_DISCONNECTED -> "powerDisconnected"
            EVENT_ON_BLUETOOTH_ANY_CONNECTED -> "bluetoothAnyConnected"
            EVENT_ON_BLUETOOTH_ANY_DISCONNECTED -> "bluetoothAnyDisconnected"
            EVENT_ON_MANUAL_TRIGGER -> "manualTrigger"
            else -> "undefined"
        }
        return "Event(type=$typeName, compInfo=$componentInfo)"
    }

    fun putExtra(key: Int, value: Any) {
        extras.put(key, value)
    }

    private fun extrasHashcode(): Int {
        var hash = 0
        extras.forEach { key, value ->
            hash += 31 * hash + key + value.hashCode()
        }
        return hash
    }

    override fun hashCode(): Int {
        var result = _type
        result = 31 * result + componentInfo.hashCode()
        result = 31 * result + extrasHashcode()
        return result
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Event) return false

        if (_type != other._type) return false
        if (componentInfo != other.componentInfo) return false
        if (extrasHashcode() != other.extrasHashcode()) return false

        return true
    }


}