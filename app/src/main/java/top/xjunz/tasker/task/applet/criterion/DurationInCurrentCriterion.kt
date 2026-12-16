/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService

/**
 * Succeeds when the current app/activity has been shown for at least the
 * configured duration (milliseconds).
 *
 * @author xjunz 2024/11/10
 */
class DurationInCurrentCriterion(private val useActivity: Boolean) : Applet() {

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val raw = values.values.firstOrNull()
        val duration = raw?.let {
            when (it) {
                is Long -> it
                is Int -> it.toLong()
                is Number -> it.toLong()
                else -> null
            }
        }
        val current = if (useActivity) {
            currentService.getDurationInCurrentActMills()
        } else {
            currentService.getDurationInCurrentAppMills()
        }
        val ok = duration != null && current >= duration
        logcat("DurationInCurrentCriterion: useActivity=$useActivity raw=$raw type=${raw?.javaClass?.simpleName} duration=${duration ?: "null"} current=$current result=$ok")
        if (duration == null) return AppletResult.EMPTY_FAILURE
        return AppletResult.emptyResult(ok)
    }
}