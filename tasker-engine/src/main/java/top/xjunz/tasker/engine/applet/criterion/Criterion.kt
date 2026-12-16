/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.criterion

import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.ContainerFlow
import top.xjunz.tasker.engine.applet.base.ScopeFlow
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * The base criterion applet abstraction.
 *
 * @param T the target to be matched
 * @param V the value used to match a target
 *
 * @author xjunz 2022/08/06
 */
abstract class Criterion<T, V> : Applet() {

    protected val isScoped by lazy {
        var p = parent
        while (p is ContainerFlow) {
            p = p?.parent
        }
        p is ScopeFlow<*>
    }

    /**
     * Resolve the raw match target.
     *
     * If this applet [isScoped], returns the target from its scope. Otherwise, by default, we expect
     * the match target to be the first reference. If the match target is not from arguments, this
     * returns a [Unit]. For example, as for a criterion checking whether the device is charging, the
     * match target (charging status) is obtained from a system API directly.
     *
     * Two cases are kept strictly apart:
     * - **No reference declared at index 0** (e.g. charging state, image matching, battery level):
     *   the target never comes from an argument, so [Unit.casted] is returned exactly as before.
     * - **A reference is declared at index 0**: the referent may be unregistered or may currently
     *   hold no value (e.g. `ForEachFile.currentFile` is cleared once the loop leaves its body, so a
     *   condition placed after the loop can still see a stale reference name). That is reported as
     *   `null`, so [apply] can fail this single evaluation gracefully. Returning [Unit] there used
     *   to hand a `kotlin.Unit` to a matcher expecting e.g. a `String`, which surfaced as a
     *   [ClassCastException] that killed the whole task.
     *
     * @return the resolved target, or `null` when a declared reference cannot be resolved now.
     */
    private fun getMatchTargetOrNull(runtime: TaskRuntime): Any? {
        if (isScoped) return runtime.getTarget<Any>()
        // Some criteria (e.g. image matching, network state) have no external
        // target at all: their match target is obtained from system APIs or the
        // screen itself. Only read the reference argument when one is declared.
        if (references.containsKey(0)) {
            return runtime.getReferenceArgument(this, 0)
        }
        return Unit.casted()
    }

    /**
     * Get the match value.
     *
     * We expect the first value to be the match value. If the first value is null, then this returns
     * the default value (from [getDefaultMatchValue]).
     */
    private fun getMatchValue(runtime: TaskRuntime): V {
        return values.values.firstOrNull()?.casted() ?: getDefaultMatchValue(runtime)
    }

    /**
     * The default value when [getMatchValue] is null.
     */
    open fun getDefaultMatchValue(runtime: TaskRuntime): V {
        throw NotImplementedError("Default value is not defined while value is null!")
    }

    final override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val value = getMatchValue(runtime)
        val resolvedTarget = getMatchTargetOrNull(runtime)
        if (resolvedTarget == null) {
            // A reference was declared but cannot be resolved now. Fail this single evaluation
            // instead of casting a bogus `Unit` (or anything else) to the criterion's target type.
            // The failed result flows through the normal failure path, so the enclosing `If` just
            // does not match and the task keeps running instead of dying with a ClassCastException.
            runtime.trace("Criterion.apply: target unresolved refs=${references[0]}")
            return AppletResult.EMPTY_FAILURE
        }
        val target = resolvedTarget.casted<T>()
        val valueClass = value?.let { it.javaClass.simpleName } ?: "null"
        runtime.trace("Criterion.apply: value=$value target=$target valueClass=$valueClass")
        val raw = matchTarget(target, value)
        runtime.updateFingerprint(raw.actual)
        val result: AppletResult
        if (isInverted) {
            result = if (raw.isSuccessful) {
                AppletResult.failed(raw.actual)
            } else {
                AppletResult.EMPTY_SUCCESS
            }
            raw.recycle()
        } else {
            // Clear unnecessary actual value
            if (raw.isSuccessful) {
                raw.actual = null
            }
            result = raw
        }
        return result
    }

    /**
     * Check whether the [target] and [value] are matched.
     */
    protected abstract suspend fun matchTarget(target: T, value: V): AppletResult
}