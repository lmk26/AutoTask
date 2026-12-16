/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.ScopeFlow
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.ktx.ensureRefresh

/**
 * A [ScopeFlow] that switches [UiObjectTarget.source] to related nodes
 * (parent / child / relative position) and runs child rules against each of them.
 *
 * Inverted semantics: succeeds when NONE of the candidates satisfied the child rules.
 *
 * @author xjunz 2024/11/10
 */
abstract class UiObjectHierarchyFlow : ScopeFlow<UiObjectTarget>() {

    override var isInvertible: Boolean = true

    override fun initializeTarget(runtime: TaskRuntime): UiObjectTarget {
        return UiObjectTarget()
    }

    /**
     * Candidate nodes to run child rules against.
     */
    protected abstract fun candidates(source: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo>

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val source = runtime.target.source
        source.ensureRefresh()
        var matched = false
        for (candidate in candidates(source)) {
            candidate.ensureRefresh()
            runtime.target.source = candidate
            if (super.applyFlow(runtime).isSuccessful) {
                matched = true
                break
            }
        }
        return AppletResult.emptyResult(if (isInverted) !matched else matched)
    }
}