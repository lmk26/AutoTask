/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.AudioManagerBridge
import top.xjunz.tasker.bridge.BatteryManagerBridge
import top.xjunz.tasker.bridge.DisplayManagerBridge
import top.xjunz.tasker.bridge.PowerManagerBridge
import top.xjunz.tasker.engine.applet.criterion.booleanCriterion
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.BatteryChargingCriterion
import top.xjunz.tasker.task.applet.criterion.ChargingTypeCriterion
import top.xjunz.tasker.task.applet.criterion.KeyguardLockedCriterion
import top.xjunz.tasker.task.applet.criterion.NumberRangeCriterion.Companion.simpleNumberRangeCriterion
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * @author xjunz 2022/11/10
 */
class GlobalCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    @AppletOrdinal(0x0000)
    val isScreenPortrait = invertibleAppletOption(R.string.screen_orientation_portrait) {
        booleanCriterion {
            val realSize = DisplayManagerBridge.size
            realSize.x < realSize.y
        }
    }

    /**
     * 「正在充电」. Backed by [BatteryChargingCriterion] rather than an inline lambda, because the
     * guarded access has to live in one place and because the criterion needs its own three-state
     * result: a process that cannot measure the charging state at all (the Android 17 Shizuku
     * case, where `registerReceiver` throws and the broadcast-derived fallback is permanently
     * `false`) must make the condition miss in **both** polarities, not satisfy the negated one.
     */
    @AppletOrdinal(0x0010)
    val isBatteryCharging = invertibleAppletOption(R.string.is_charging) {
        BatteryChargingCriterion()
    }

    @AppletOrdinal(0x0011)
    val batteryCapacityRange = invertibleAppletOption(R.string.in_battery_capacity_range) {
        simpleNumberRangeCriterion {
            BatteryManagerBridge.capacity
        }
    }.withValueArgument<Int>(
        R.string.in_battery_capacity_range, VariantArgType.INT_PERCENT, true
    ).withSingleValueDescriber<Collection<Int?>> {
        val first = it.firstOrNull()
        val last = it.lastOrNull()
        if (first == null && last != null) {
            R.string.format_percent_less_than.format(last)
        } else if (last == null && first != null) {
            R.string.format_percent_larger_than.format(first)
        } else if (last == first) {
            "$first%"
        } else {
            R.string.format_percent_range.format(first, last)
        }
    }

    // Device state
    @AppletOrdinal(0x0012)
    val isScreenOn = invertibleAppletOption(R.string.is_screen_on) {
        booleanCriterion {
            PowerManagerBridge.isScreenOn
        }
    }

    /**
     * How the device is being powered (AC / USB / wireless / dock), instead of just
     * "is it charging". Backed by `BatteryManager.EXTRA_PLUGGED`, which is a bitmask.
     *
     * Uses [propertyCriterion] (target-less), so the expected source comes from
     * [ChargingTypeCriterion]'s own `values`, not from the factory lambda — the latter runs
     * before the applet instance exists and therefore cannot see any argument.
     */
    @AppletOrdinal(0x0015)
    val chargingType = invertibleAppletOption(R.string.charging_type) {
        ChargingTypeCriterion()
    }.withValueArgument<Int>(R.string.charging_type, VariantArgType.INT_CHARGING_TYPE)

    /**
     * 「设备锁定时」. Backed by [KeyguardLockedCriterion] rather than an inline lambda, because the
     * guarded access has to live in one place (see [KeyguardManagerBridge]) and because the
     * criterion needs its own three-state result: a service that cannot be obtained in this
     * process (the Android 17 Shizuku case) must make the condition miss in **both** polarities,
     * not satisfy the negated one. The previous inline form called `getSystemService` unguarded,
     * so every evaluation threw in that process.
     */
    @AppletOrdinal(0x0013)
    val isKeyguardLocked = invertibleAppletOption(R.string.is_keyguard_locked) {
        KeyguardLockedCriterion()
    }

    @AppletOrdinal(0x0014)
    val volumePercent = invertibleAppletOption(R.string.volume_percent) {
        simpleNumberRangeCriterion {
            AudioManagerBridge.getVolumePercent(AudioManagerBridge.STREAM_MEDIA)
        }
    }.withValueArgument<Int>(R.string.volume_percent, VariantArgType.INT_PERCENT, true)
        .withSingleValueDescriber<Collection<Int?>> {
            val first = it.firstOrNull()
            val last = it.lastOrNull()
            if (first == null && last != null) {
                R.string.format_percent_less_than.format(last)
            } else if (last == null && first != null) {
                R.string.format_percent_larger_than.format(first)
            } else if (last == first) {
                "$first%"
            } else {
                R.string.format_percent_range.format(first, last)
            }
        }
}