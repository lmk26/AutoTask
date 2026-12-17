/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.content.ComponentName
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService

/**
 * Succeeds when the activity currently shown equals the value
 * (e.g. "com.android.settings/.Settings").
 *
 * @author xjunz 2024/11/10
 */
class TopActMatchesCriterion : Applet() {

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val target = values.values.firstOrNull()?.toString()
        if (target.isNullOrBlank()) {
            return AppletResult.EMPTY_FAILURE
        }
        val current = currentService.getCurrentComponentInfo().getComponentName()
        val matched = current != null && current == ComponentName.unflattenFromString(target)
        return AppletResult.emptyResult(if (isInverted) !matched else matched)
    }
}