/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.event.NotificationCache

/**
 * A condition that succeeds when a notification from the configured
 * package exists in the recent-notification cache.
 *
 * @author xjunz 2024/11/10
 */
class NotificationExistsCriterion : Applet() {

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val target = values.values.firstOrNull()?.toString()
        val exists = if (target.isNullOrBlank()) {
            NotificationCache.exists()
        } else {
            NotificationCache.exists(packageName = target)
        }
        return AppletResult.emptyResult(exists)
    }
}