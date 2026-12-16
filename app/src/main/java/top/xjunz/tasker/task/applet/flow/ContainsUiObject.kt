/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.ScopeFlow
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.ktx.UiSearchOptions
import top.xjunz.tasker.ktx.UiSearchStats
import top.xjunz.tasker.ktx.ensureRefresh
import top.xjunz.tasker.ktx.findFirstWithOptions
import top.xjunz.tasker.task.applet.flow.ref.UiObjectReferent
import top.xjunz.tasker.task.applet.option.AppletOptionFactory

/**
 * @author xjunz 2022/08/25
 */
open class ContainsUiObject : ScopeFlow<UiObjectTarget>() {

    override var isInvertible: Boolean = true

    override val isRepetitive: Boolean = true

    protected var matchedNode: AccessibilityNodeInfo? = null

    /**
     * How many arguments the registered option for this applet declares.
     *
     * The two search toggles are looked up by their index in [values], but only *one* of the
     * flows using this base class declares them (`UiObjectFlowRegistry.containsUiObject`, whose
     * arguments are `[0] = search root reference, [1] = include invisible, [2] = optimize
     * speed`). Every other flow built on this base class declares fewer arguments — usually none
     * at all — so an unconditional `values[1]`/`values[2]` read would pick up whatever happens to
     * sit at that index in a stale or hand-edited task file. Reading the declared count from the
     * registry keeps the index honest:
     *
     *  - reads the toggles: `UiObjectFlowRegistry.containsUiObject` (3 arguments);
     *  - never reads them: `ClickUiObjectIfExists` (0), `ClickButtonWithText` (1),
     *    `ClickUiObjectWithText` (1), `InputTextToFirstTextField` (1),
     *    `FindUiObjectInCurrentWindow` (never created from an option).
     *    `ScrollIntoUiObject` / `UiObjectMatches` do not extend this class.
     *
     * `ClickUiObjectIfExists` in particular must always search with
     * `includeInvisible = false, optimizeSpeed = false`.
     */
    private val declaredArgCount: Int by lazy {
        runCatching {
            AppletOptionFactory.preloadIfNeeded()
            AppletOptionFactory.requireOption(this).arguments.size
        }.getOrDefault(0)
    }

    override fun initializeTarget(runtime: TaskRuntime): UiObjectTarget {
        return UiObjectTarget()
    }

    protected open fun getUiObjectSearchRoot(runtime: TaskRuntime): AccessibilityNodeInfo? {
        return runtime.getReferenceArgument(this, 0) as? AccessibilityNodeInfo
    }

    protected open suspend fun matchUiObject(
        node: AccessibilityNodeInfo,
        runtime: TaskRuntime
    ): Boolean {
        return super.applyFlow(runtime).isSuccessful
    }

    /** Reads a boolean argument by index, defaulting to `false` when it is absent. */
    protected fun booleanArg(runtime: TaskRuntime, which: Int): Boolean {
        // Only trust an index that the applet's own option actually declares. See
        // [declaredArgCount]: without this guard, a flow that declares no search toggles would
        // inherit values that belong to something else entirely.
        if (which >= declaredArgCount) return false
        return values[which] as? Boolean
            ?: (values[which] as? String)?.toBooleanStrictOrNull()
            ?: false
    }

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val ctx = runtime.target
        val root = getUiObjectSearchRoot(runtime)
        if (root == null) {
            logcat("UiSearch: applet=${javaClass.simpleName} root=null")
            return AppletResult.EMPTY_FAILURE
        }
        root.ensureRefresh()
        // The two search toggles of the original app. Argument indexes 1 and 2 are the extra
        // boolean values declared by the registry; index 0 stays the search root reference.
        val options = UiSearchOptions(
            includeInvisible = booleanArg(runtime, ARG_INCLUDE_INVISIBLE),
            optimizeSpeed = booleanArg(runtime, ARG_OPTIMIZE_SPEED),
        )
        // Samples collected during the walk and emitted only if nothing is found, so the
        // success path stays silent. Both lists are capped, so a huge tree cannot flood logcat.
        val skippedSamples = ArrayList<String>(SKIPPED_SAMPLE_LIMIT)
        val evaluatedSamples = ArrayList<String>(EVALUATED_SAMPLE_LIMIT)
        val strictStats = UiSearchStats().also { stats ->
            stats.onInvisibleSkip = { node ->
                if (skippedSamples.size < SKIPPED_SAMPLE_LIMIT) {
                    skippedSamples.add(describe(node))
                }
            }
        }
        val matcher: suspend (String, AccessibilityNodeInfo) -> Boolean = { pass, candidate ->
            ctx.source = candidate
            val matched = matchUiObject(candidate, runtime)
            if (evaluatedSamples.size < EVALUATED_SAMPLE_LIMIT) {
                // Record what the matcher actually saw. This is the only way to distinguish
                // "the node was never offered to the matcher" (visibility filter) from
                // "the node was offered and rejected by a child condition".
                evaluatedSamples.add(
                    "$pass ${describe(candidate)} visible=${visibleOf(candidate)} matched=$matched"
                )
            }
            matched
        }
        var node = root.findFirstWithOptions(false, options, strictStats) {
            matcher("strict", it)
        }
        var fallbackStats: UiSearchStats? = null
        // The lenient retry is only for the positive ("does contain / find it") direction. On the
        // inverted direction ("does not contain X") a hit means failure, so widening the search
        // there would silently invert the outcome for rules that never asked for the lenient
        // pass. Leave that direction exactly as it was.
        if (node == null && !options.includeInvisible && !isInverted) {
            // Strict first, lenient as a fallback. Several OEM accessibility implementations
            // report `isVisibleToUser == false` for perfectly clickable nodes (a tile behind a
            // clipped parent container, a window flagged as non-interactive), and the hard
            // visibility filter in `findFirstWithOptions` skips those nodes *entirely* — they
            // never reach the matcher at all, which surfaces to the user as "widget not found"
            // even though the class and the view id matched. So a strict search that finds
            // nothing is retried once with invisible nodes included. A strict match always wins,
            // so the choice among visible candidates is unchanged, and the visibility filter
            // itself stays in place for the strict pass and for explicit `includeInvisible` use.
            root.ensureRefresh()
            fallbackStats = UiSearchStats()
            node = root.findFirstWithOptions(
                false, options.copy(includeInvisible = true), fallbackStats
            ) {
                matcher("fallback", it)
            }
        }
        if (node == null) {
            // Diagnostic line: written only when nothing matched, so a successful run stays
            // silent. `adb logcat -s AutomatorTrace` then explains *why* a rule reported
            // "widget not found" — whether the node never reached the matcher (visibility
            // filter) or reached it and was rejected by a child condition.
            val fallbackDesc = fallbackStats.run {
                if (this == null) {
                    "not-needed"
                } else {
                    "visited=$visited candidates=$candidates skippedInvisible=$skippedInvisible"
                }
            }
            logcat(
                "UiSearch: noMatch applet=${javaClass.simpleName} " +
                    "includeInvisible=${options.includeInvisible} " +
                    "optimizeSpeed=${options.optimizeSpeed} " +
                    "strict{visited=${strictStats.visited} " +
                    "candidates=${strictStats.candidates} " +
                    "skippedInvisible=${strictStats.skippedInvisible}} " +
                    "fallback{$fallbackDesc} " +
                    "evaluatedSamples=${evaluatedSamples.size} childConditions=${size}"
            )
            skippedSamples.forEach { logcat("UiSearch: skipped-by-visibility node $it") }
            evaluatedSamples.forEach { logcat("UiSearch: evaluated node $it") }
        }
        if (isInverted) {
            return AppletResult.emptyResult(node == null)
        }
        matchedNode = node
        return if (node != null) UiObjectReferent(node).asResult() else AppletResult.EMPTY_FAILURE
    }

    override fun onPostApply(runtime: TaskRuntime) {
        super.onPostApply(runtime)
        matchedNode = null
    }

    companion object {
        const val ARG_INCLUDE_INVISIBLE = 1
        const val ARG_OPTIMIZE_SPEED = 2

        /** How many nodes rejected by the visibility filter to describe in the failure log. */
        private const val SKIPPED_SAMPLE_LIMIT = 5

        /** How many nodes handed to the matcher to describe in the failure log. */
        private const val EVALUATED_SAMPLE_LIMIT = 10

        private fun describe(node: AccessibilityNodeInfo): String {
            return runCatching {
                val desc = node.contentDescription?.toString()
                "class=${node.className} id=${node.viewIdResourceName} " +
                    "desc=${desc?.take(24)}"
            }.getOrElse { "unreadable(${it.javaClass.simpleName})" }
        }

        /**
         * `isVisibleToUser` sampled defensively: reading it on a recycled or otherwise stale
         * node can throw, and a diagnostic must never be the thing that kills the task.
         */
        private fun visibleOf(node: AccessibilityNodeInfo): String {
            return runCatching { node.isVisibleToUser.toString() }.getOrDefault("unreadable")
        }
    }
}
