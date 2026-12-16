/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import android.os.SystemClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.If
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService
import java.util.concurrent.TimeUnit

/**
 * Pauses the current flow until the user next enters the app (or activity)
 * that was foreground when this action ran. Polls new package-enter events
 * forwarded to the runtime by the resident scheduler.
 *
 * @author xjunz 2024/11/10
 */
class PauseUntilNextEnter(private val useActivity: Boolean) : If() {

    override val requiredIndex: Int = -1

    private val totalTimeout: Long = TimeUnit.HOURS.toMillis(2)

    private val checkInterval: Long = 1_000

    private var targetComponent: String? = null

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val current = currentService.getCurrentComponentInfo()
        targetComponent = if (useActivity) {
            current.getComponentName()?.flattenToString() ?: current.packageName
        } else {
            current.packageName
        }
        var elapsed = 0L
        while (elapsed < totalTimeout) {
            val start = SystemClock.uptimeMillis()
            coroutineScope {
                val deferred = async(start = CoroutineStart.LAZY) {
                    delay(checkInterval)
                }
                deferred.join()
            }
            elapsed += SystemClock.uptimeMillis() - start
            if (matchOnEvent(runtime).isSuccessful) {
                return AppletResult.EMPTY_SUCCESS
            }
        }
        return AppletResult.EMPTY_FAILURE
    }

    private suspend fun matchOnEvent(runtime: TaskRuntime): AppletResult {
        val hit = runtime.events?.find {
            it.type == Event.EVENT_ON_PACKAGE_ENTERED
        }
        if (hit == null) return AppletResult.EMPTY_FAILURE
        val comp = hit.componentInfo
        val entered = if (useActivity) {
            val pkg = comp.packageName
            val act = comp.activityName
            if (pkg == null || act == null) null else "$pkg/$act"
        } else {
            comp.packageName
        }
        return AppletResult.emptyResult(entered != null && entered == targetComponent)
    }
}