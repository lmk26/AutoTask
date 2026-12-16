/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.bridge.KeyguardManagerBridge
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * 「设备锁定时」 — whether the keyguard is up.
 *
 * The plain two-valued form cannot express "this process cannot read the keyguard at all", and
 * the option is **invertible**, so the obvious fallbacks are not safe:
 *
 *  - `getOrDefault(false)` ("pretend it is unlocked") makes the plain condition miss, which is
 *    fine, but makes `如果 不是 设备锁定时` **match** — the user's task fires on a state nobody
 *    measured;
 *  - `getOrDefault(true)` moves the same false trigger to the other polarity.
 *
 * So this criterion keeps a third state. [KeyguardManagerBridge.isKeyguardLockedOrNull] returning
 * `null` means "unknown", and `Criterion.apply` negates by swapping success for failure (see
 * [Criterion.apply]'s `isInverted` branch), so "unknown" has to be expressed **relative to the
 * current polarity**: a failure when not inverted, a success when inverted. Both then land on a
 * plain `EMPTY_FAILURE`, i.e. the condition does not match in either polarity.
 *
 * That is the entire point — `如果`/`如果不是` both stay inactive, instead of the negated form
 * becoming a silent false trigger. The cost is that on a device where this service is
 * unavailable, 「设备锁定」 can never match at all (even the negated form). That is a deliberate
 * downgrade from the previous behaviour, where the whole run died with an exception.
 *
 * The "unknown" state is not silent: [KeyguardManagerBridge] writes one line to logcat per
 * outage, and a condition that misses shows up as the usual `XTask: failure at` / reason line.
 * Throwing instead would abort the run, which is a strictly worse failure mode than a condition
 * that misses.
 *
 * @author xjunz 2026/12/11
 */
class KeyguardLockedCriterion : Criterion<Unit, Boolean>() {

    override fun getDefaultMatchValue(runtime: TaskRuntime): Boolean {
        return true
    }

    override suspend fun matchTarget(target: Unit, value: Boolean): AppletResult {
        val locked = KeyguardManagerBridge.isKeyguardLockedOrNull() ?: return unknownResult()
        return AppletResult.emptyResult(locked == value)
    }

    /**
     * A result that stays a failure after [Criterion.apply]'s inversion, so "unknown" never
     * becomes a match in either polarity.
     *
     * `Criterion.apply` returns `EMPTY_SUCCESS` for a *raw failure* when the applet is inverted,
     * and `failed(raw.actual)` (a failure) for a *raw success*. A raw success is therefore the
     * only shape that survives inversion as a failure; the actual value is irrelevant because the
     * condition reports no measured value here.
     */
    private fun unknownResult(): AppletResult {
        return if (isInverted) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }
}
