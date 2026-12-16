/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import top.xjunz.shared.trace.logcat

/**
 * Battery state for the current process, in every operating mode.
 *
 * ### Why this is not a one-liner
 *
 * The obvious implementation reads the sticky `ACTION_BATTERY_CHANGED` broadcast, and that is
 * exactly what this file used to do. It works in the app process and **fails completely in the
 * privileged (Shizuku / uid 2000) process**: `Context.registerReceiver` there throws
 * `SecurityException: Unable to find app for caller android.app.ApplicationThreadProxy@…
 * when registering receiver` (confirmed on a real device, `_l2.txt:6636`). The old code wrapped
 * that call in `runCatching` and fell back to [BatteryManager.isCharging] — which only reports
 * *the last battery broadcast this process received*. A process that can never register a
 * receiver never receives one, so 「正在充电」 was permanently `false`, while 「音量百分比」
 * (a plain binder read) kept working. That contrast is what the user reported.
 *
 * So state is resolved through an ordered chain, and the chain itself lives in
 * [BatterySourceDecision] (pure, JVM-testable) rather than inline here:
 *
 *  1. **sticky broadcast** — exact, but only usable in the app process (see above);
 *  2. **`getIntProperty(BATTERY_PROPERTY_STATUS)`** — a plain binder call that also works in the
 *     privileged process. Covers the *charging state*; the platform has **no** equivalent
 *     property for the *power source* (none of `STATUS`/`CAPACITY`/`CHARGE_COUNTER`/
 *     `CURRENT_*`/`ENERGY_COUNTER` is a `BATTERY_PLUGGED_*` bitmask), which is why
 *     [pluggedTypeOrNull] goes straight to level 3;
 *  3. **`/sys/class/power_supply`** — the only non-broadcast source of the power source, and a
 *     fallback for the charging state too (see [PowerSupplySysfs]);
 *  4. **last known value**, kept for a short window and always reported as [BatterySource.CACHE]
 *     so "a recent sample" is never confused with "the current sample".
 *
 * [BatteryManager.isCharging] is **deliberately no longer a fallback**: it is the API whose
 * broadcast-dependent semantics caused this bug.
 *
 * ### Failure is three-valued, on purpose
 *
 * [isChargingOrNull] / [pluggedTypeOrNull] return `null` when no level could measure the state.
 * Both conditions built on them are **invertible**, so collapsing "unknown" to `false` would make
 * 「不是正在充电」 / 「不是充电方式…」 match on a device state nobody measured — the same trap that
 * was fixed for 「设备锁定时」. The non-null accessors remain for callers that treat "unknown" as
 * "no".
 *
 * @author xjunz 2022/11/10
 */
object BatteryManagerBridge {

    private val batteryManager: BatteryManager? by lazy {
        runCatching { ContextBridge.getContext().getSystemService(BatteryManager::class.java) }
            .getOrNull()
    }

    /**
     * Reads the sticky [Intent.ACTION_BATTERY_CHANGED] broadcast. Registering with a null
     * receiver simply returns the last sticky intent, which reflects the very latest state.
     *
     * Returns `null` on every process that cannot register a receiver — in particular the
     * privileged one, where this throws `SecurityException`. That is not an error worth a stack
     * trace: it is the documented reason levels 2–4 exist, and the effective level is logged once
     * when it changes instead.
     */
    private fun readBatteryChangedIntent(): Intent? {
        return runCatching {
            ContextBridge.getContext()
                .registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
    }

    // ---- level 2: binder properties -------------------------------------------------------

    /**
     * `BATTERY_PROPERTY_STATUS` (API 26+) as a `BATTERY_STATUS_*` value, or `null` when this
     * platform/process cannot answer. The platform returns `Integer.MIN_VALUE` for an unsupported
     * property, and some ROMs answer `UNKNOWN`; both are treated as "this level has no answer",
     * so the chain keeps falling through instead of claiming `false`.
     */
    private fun readStatusProperty(): Int? {
        val bm = batteryManager ?: return null
        val status = runCatching {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
        }.getOrNull() ?: return null
        return status.takeIf {
            it == BatteryManager.BATTERY_STATUS_CHARGING ||
                it == BatteryManager.BATTERY_STATUS_DISCHARGING ||
                it == BatteryManager.BATTERY_STATUS_FULL ||
                it == BatteryManager.BATTERY_STATUS_NOT_CHARGING
        }
    }

    private fun readCapacityProperty(): Int? {
        val bm = batteryManager ?: return null
        return runCatching {
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrNull()?.takeIf { it in 0..100 }
    }

    // ---- level 4: short-lived memory ------------------------------------------------------

    private class Cached<T>(val value: T, val at: Long) {
        val ageMills: Long get() = SystemClock.elapsedRealtime() - at
    }

    @Volatile
    private var cachedCharging: Cached<Boolean>? = null

    @Volatile
    private var cachedPlugged: Cached<Int>? = null

    // ---- effective-level logging (one line per change, never per evaluation) ---------------

    @Volatile
    private var loggedChargingSource: BatterySource? = null

    @Volatile
    private var loggedPluggedSource: BatterySource? = null

    /**
     * Writes one line when the level that answered *changed*.
     *
     * A condition can be evaluated many times per task run, so an unconditional line would be
     * pure noise (and, at the trace file's 3h window, actively harmful). Logging only transitions
     * still answers the question this bug raised — "which level produced this verdict?" — from an
     * exported `trace.log`. `BatteryManagerBridge:` is in `TraceFileLog.PERSIST_KEYS`.
     */
    private fun logSourceChange(kind: String, source: BatterySource, detail: String) {
        val previous = if (kind == "charging") loggedChargingSource else loggedPluggedSource
        if (previous == source) return
        if (kind == "charging") {
            loggedChargingSource = source
        } else {
            loggedPluggedSource = source
        }
        val verdict = when (source) {
            BatterySource.BROADCAST -> "$kind from sticky broadcast ($detail)"
            BatterySource.BINDER -> "$kind from battery property ($detail)"
            BatterySource.SYSFS -> "$kind from sysfs ($detail)"
            BatterySource.CACHE -> "$kind from a recent cached sample ($detail)"
            BatterySource.NONE -> "$kind unavailable in this process, " +
                "conditions on it stay inactive ($detail)"
        }
        logcat("BatteryManagerBridge: $verdict")
    }

    // ---- public surface -------------------------------------------------------------------

    /**
     * Whether the device is charging right now, or `null` when no level could measure it.
     *
     * Invertible conditions must use this three-valued form, so "unknown" cannot be turned into a
     * match by inversion (see [top.xjunz.tasker.task.applet.criterion.BatteryChargingCriterion]).
     */
    val isChargingOrNull: Boolean?
        get() {
            val intent = readBatteryChangedIntent()
            val broadcastStatus = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                ?.takeIf { it != -1 }
            val binderStatus = readStatusProperty()
            val sysfs = PowerSupplySysfs.read()
            val cached = cachedCharging
            val decision = BatterySourceDecision.charging(
                broadcastStatus = broadcastStatus,
                binderStatus = binderStatus,
                sysfs = sysfs?.charging,
                cached = cached?.value,
                cachedAgeMills = cached?.ageMills,
            )
            val measured = decision.value
            if (measured != null && decision.source != BatterySource.CACHE) {
                cachedCharging = Cached(measured, SystemClock.elapsedRealtime())
            }
            logSourceChange(
                "charging", decision.source,
                "broadcast=${broadcastStatus?.let(::statusName) ?: "-"} " +
                    "property=${binderStatus?.let(::statusName) ?: "-"} " +
                    "sysfs=${sysfs?.charging ?: "-"} value=${measured ?: "?"}"
            )
            return measured
        }

    /** Convenience form of [isChargingOrNull] for callers that accept `false` for "unknown". */
    val isCharging: Boolean
        get() = isChargingOrNull == true

    /**
     * Battery percentage, or `-1` when unknown.
     *
     * **Order and behaviour deliberately unchanged.** This accessor already worked in the
     * privileged process (its `BATTERY_PROPERTY_CAPACITY` fallback does not need the broadcast),
     * and users report that 「电量」 conditions do fire. The fix must not regress it, so the
     * broadcast is still preferred and the property fallback is merely null-safe now.
     */
    val capacity: Int
        get() {
            val intent = readBatteryChangedIntent()
            if (intent != null) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    return level * 100 / scale
                }
            }
            return readCapacityProperty() ?: -1
        }

    /**
     * How the device is being powered, as `BatteryManager.BATTERY_PLUGGED_*` bits, or `null`
     * when no level could measure it.
     *
     * The values match the platform constants so a task file stores a plain int:
     *  - `0`       = not plugged in
     *  - `1` (AC)  = a mains charger
     *  - `2` (USB) = a USB host / computer
     *  - `4` (WIRELESS) = wireless charging
     *  - `8` (DOCK)     = an automotive/desk dock
     *
     * A device can report more than one bit at once, hence a bitmask rather than an enum.
     * This is what the original app's "charging type" condition exposes.
     */
    val pluggedTypeOrNull: Int?
        get() {
            val intent = readBatteryChangedIntent()
            // `EXTRA_PLUGGED` has no "missing" sentinel: `0` is a real answer (nothing connected),
            // so absence of the extra — not the value 0 — is what makes this level unusable.
            val broadcastPlugged =
                if (intent != null && intent.hasExtra(BatteryManager.EXTRA_PLUGGED)) {
                    intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, PLUGGED_NONE)
                } else {
                    null
                }
            val sysfs = PowerSupplySysfs.read()
            val cached = cachedPlugged
            val decision = BatterySourceDecision.plugged(
                broadcastPlugged = broadcastPlugged,
                sysfsPlugged = sysfs?.plugged,
                cached = cached?.value,
                cachedAgeMills = cached?.ageMills,
            )
            val measured = decision.value
            if (measured != null && decision.source != BatterySource.CACHE) {
                cachedPlugged = Cached(measured, SystemClock.elapsedRealtime())
            }
            logSourceChange(
                "pluggedType", decision.source,
                "broadcast=${broadcastPlugged ?: "-"} sysfs=${sysfs?.plugged ?: "-"} " +
                    "value=${measured ?: "?"}"
            )
            return measured
        }

    /** Convenience form of [pluggedTypeOrNull]; "unknown" collapses to [PLUGGED_NONE]. */
    val pluggedType: Int
        get() = pluggedTypeOrNull ?: PLUGGED_NONE

    /** Readable name for a `BATTERY_STATUS_*` value, for the one-line source log. */
    private fun statusName(status: Int): String = when (status) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
        BatteryManager.BATTERY_STATUS_FULL -> "full"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
        else -> "status#$status"
    }

    const val PLUGGED_NONE = 0
    const val PLUGGED_AC = BatteryManager.BATTERY_PLUGGED_AC
    const val PLUGGED_USB = BatteryManager.BATTERY_PLUGGED_USB
    const val PLUGGED_WIRELESS = BatteryManager.BATTERY_PLUGGED_WIRELESS

    /** Only present from API 33 on; `0` on older platforms. */
    const val PLUGGED_DOCK = 8
}
