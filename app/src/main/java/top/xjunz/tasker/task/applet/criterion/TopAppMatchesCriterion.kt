/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService

/**
 * Succeeds when the package currently in the foreground equals the value.
 *
 * @author xjunz 2024/11/10
 */
class TopAppMatchesCriterion : Applet() {

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val target = values.values.firstOrNull()?.toString()
        if (target.isNullOrBlank()) {
            return AppletResult.EMPTY_FAILURE
        }
        val current = currentService.getCurrentComponentInfo().packageName
        val matched = current == target
        return AppletResult.emptyResult(if (isInverted) !matched else matched)
    }
}