/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.bridge.BatteryManagerBridge
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * 「正在充电」 — whether the device is being charged.
 *
 * The plain two-valued form cannot express "this process cannot read the charging state at
 * all", and the option is **invertible**, so the obvious fallbacks are not safe:
 *
 *  - `getOrDefault(false)` ("pretend it is not charging") makes the plain condition miss, which
 *    looks fine, but makes `如果 不是 正在充电` **match** — the user's task fires on a state
 *    nobody measured (this is exactly what the reported bug did);
 *  - `getOrDefault(true)` moves the same false trigger to the other polarity.
 *
 * So this criterion keeps a third state. [BatteryManagerBridge.isChargingOrNull] returning
 * `null` means "unknown", and `Criterion.apply` negates by swapping success for failure, so
 * "unknown" has to be expressed **relative to the current polarity**: a raw success when
 * inverted, a raw failure when not. Both then land on a plain `EMPTY_FAILURE`, i.e. the
 * condition does not match in either polarity.
 *
 * That is the entire point — `如果` / `如果不是` both stay inactive instead of the negated form
 * becoming a silent false trigger. The cost is that on a process where every level in
 * [BatteryManagerBridge] fails, 「正在充电」 cannot match at all (not even inverted). Throwing
 * instead would abort the whole run, a strictly worse failure mode.
 *
 * The "unknown" state is not silent: [BatteryManagerBridge] writes one line per source-level
 * change (e.g. `charging from battery property …`, or `charging unavailable in this process …`),
 * which reaches `trace.log`, and a condition that misses still shows up as the usual
 * `XTask: failure at` / reason line.
 *
 * @author xjunz 2026/12/12
 */
class BatteryChargingCriterion : Criterion<Unit, Boolean>() {

    override fun getDefaultMatchValue(runtime: TaskRuntime): Boolean {
        return true
    }

    override suspend fun matchTarget(target: Unit, value: Boolean): AppletResult {
        val charging = BatteryManagerBridge.isChargingOrNull ?: return unknownResult()
        return AppletResult.emptyResult(charging == value)
    }

    /**
     * A result that stays a failure after [Criterion.apply]'s inversion, so "unknown" never
     * becomes a match in either polarity.
     *
     * `Criterion.apply` returns `EMPTY_SUCCESS` for a *raw failure* when the applet is inverted,
     * and `failed(raw.actual)` (a failure) for a *raw success*. A raw success is therefore the
     * only shape that survives inversion as a failure.
     */
    private fun unknownResult(): AppletResult {
        return if (isInverted) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }
}
