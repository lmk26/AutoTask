/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.ControlFlow
import top.xjunz.tasker.engine.applet.base.If
import top.xjunz.tasker.engine.applet.base.When
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.task.applet.criterion.asComponentInfoWrapper
import top.xjunz.tasker.task.applet.criterion.liveForeground
import top.xjunz.tasker.task.applet.criterion.observeForegroundEntry
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.util.formatCurrentTime

/**
 * PreloadFlow initialize global referents at [onPrepareApply].
 *
 * @author xjunz 2023/01/23
 */
class PreloadFlow : ControlFlow(), Referent {

    override val requiredIndex: Int = 0

    override val maxSize: Int = 0

    override val minSize: Int = 0

    override fun onPrepareApply(runtime: TaskRuntime) {
        super.onPrepareApply(runtime)
        runtime.registerReferent(this)
    }

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        if (runtime.events?.any { it.type == Event.EVENT_ON_CONTENT_CHANGED } == true) {
            // Scheduler precheck, this preload, and EventFilter3 share one strict sample.
            // This is not an entry gate and does not relax the type-3 event requirement.
            runtime.observeForegroundEntry()
        }
        return super.applyFlow(runtime)
    }

    private fun currentApp(runtime: TaskRuntime): ComponentInfoWrapper {
        val conditionPhase = runtime.waitingFor == null && runCatching {
            val flow = runtime.currentFlow
            val root = runtime.attachingTask.flow
            (flow.javaClass == When::class.java && root?.getOrNull(1) === flow)
                    || (flow.javaClass == If::class.java && root?.getOrNull(2) === flow)
        }.getOrDefault(false)
        // Preload is a dynamic global referent, not a frozen task-start value. Only the
        // initial root When/If phase uses the proved sample. Actions, nested/later Ifs,
        // waits, unrelated flows, and a replaced batch keep the dynamic dispatcher fallback.
        if (conditionPhase) runtime.currentAppObservation?.liveForeground()?.let {
            return it.asComponentInfoWrapper()
        }
        return currentService.getCurrentComponentInfo()
    }

    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (which) {
            0 -> currentApp(runtime)
            1 -> currentApp(runtime).packageName
            2 -> currentApp(runtime).label
            3 -> uiAutomation.rootInActiveWindow
            4 -> uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            5 -> formatCurrentTime()
            else -> super.getReferredValue(which, runtime)
        }
    }
}