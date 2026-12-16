/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.event.NotificationCache

/**
 * A condition that succeeds when the most recent notification text
 * (title or content) contains the configured value.
 *
 * @author xjunz 2024/11/10
 */
class NotificationTextCriterion(private val matchContent: Boolean) : Applet() {

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val target = values.values.firstOrNull()?.toString()
        if (target.isNullOrBlank()) {
            return AppletResult.EMPTY_FAILURE
        }
        val latest = NotificationCache.latest()
            ?: return AppletResult.EMPTY_FAILURE
        return AppletResult.emptyResult(
            if (matchContent) latest.text.contains(target)
            else latest.packageName.contains(target) || latest.text.contains(target)
        )
    }
}