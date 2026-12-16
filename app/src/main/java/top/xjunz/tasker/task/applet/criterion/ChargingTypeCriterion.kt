/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.bridge.BatteryManagerBridge
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * Matches the current power source against the configured `BatteryManager.BATTERY_PLUGGED_*`
 * value: AC / USB / wireless / dock, or "not plugged in" for `0`.
 *
 * The value is a **bitmask** on the platform side (a device may report AC|USB at once), so a
 * non-zero expectation matches whenever any of its bits is set. `0` is special-cased to mean
 * "not connected to a power source", which is how the original app's condition behaves.
 *
 * ### Why this is not a plain `equalCriterion`
 *
 * The condition is invertible and its source (the power supply) can be **unmeasurable** in the
 * privileged process — that was the reported bug: every non-AC/USB answer used to be built out of
 * a value that was really "could not read", so 「充电方式 = 无线」 never matched and its negation
 * always did. [BatteryManagerBridge.pluggedTypeOrNull] now reports "unknown" explicitly, and this
 * criterion turns that into a miss **in both polarities** (see [unknownResult]), the same
 * three-state rule as 「设备锁定时」.
 *
 * The important detail is that an *unmeasurable* source must never be folded into `0`: `0` is a
 * real answer ("nothing connected") and 「未插电」 is a condition users actually select. Folding
 * "unknown" into `0` would make 「未插电」 silently true while the phone is on a charger.
 *
 * @author chenyubo10665 2026/11/06
 */
class ChargingTypeCriterion : Criterion<Unit, Int>() {

    override fun getDefaultMatchValue(runtime: TaskRuntime): Int {
        return BatteryManagerBridge.PLUGGED_NONE
    }

    override suspend fun matchTarget(target: Unit, value: Int): AppletResult {
        val actual = BatteryManagerBridge.pluggedTypeOrNull ?: return unknownResult()
        val matched = if (value == BatteryManagerBridge.PLUGGED_NONE) {
            actual == BatteryManagerBridge.PLUGGED_NONE
        } else {
            actual and value != 0
        }
        return AppletResult.resultOf(actual) { matched }
    }

    /**
     * A result that stays a failure after [Criterion.apply]'s inversion, so an unmeasured power
     * source never becomes a match in either polarity.
     *
     * `Criterion.apply` maps a raw failure to `EMPTY_SUCCESS` when inverted and a raw success to a
     * failure, so a raw success is the only shape that survives inversion as a failure.
     */
    private fun unknownResult(): AppletResult {
        return if (isInverted) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }
}
