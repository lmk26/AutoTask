/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper

/**
 * Trigger that fires when the user taps the manual-trigger bubble while
 * inside the configured app (by package name). When no package is set,
 * fires on any tap.
 *
 * @author xjunz 2024/11/10
 */
class ManualTriggerFilter : Applet() {

    override var relation: Int = REL_OR

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == Event.EVENT_ON_MANUAL_TRIGGER
        } ?: return AppletResult.EMPTY_FAILURE

        // If the event has a task-specific ID, only match if it matches this task
        val eventTaskId = hit.getExtra<Long>(Event.EXTRA_TASK_ID)
        if (eventTaskId >= 0 && eventTaskId != runtime.attachingTask.checksum) {
            return AppletResult.EMPTY_FAILURE
        }

        val targetPkg = values.values.firstOrNull()?.toString()
        if (targetPkg.isNullOrBlank()) {
            return AppletResult.EMPTY_SUCCESS
        }
        val currentPkg = hit.componentInfo.packageName
        if (currentPkg == null || currentPkg != targetPkg) {
            return AppletResult.EMPTY_FAILURE
        }
        return ComponentInfoWrapper.wrap(hit.componentInfo).asResult()
    }
}