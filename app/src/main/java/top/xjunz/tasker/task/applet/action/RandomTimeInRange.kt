/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import top.xjunz.tasker.engine.applet.action.ArgumentAction
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.util.IntValueUtil
import kotlin.random.Random

/**
 * Picks a random time of day within the configured range and exposes it
 * as a result (millis) for later rules to reference.
 *
 * @author xjunz 2024/11/10
 */
class RandomTimeInRange : ArgumentAction(), Referent {

    private var randomMillis: Long = 0L

    override fun onPreApply(runtime: TaskRuntime) {
        super.onPreApply(runtime)
        runtime.registerReferent(this)
    }

    override suspend fun doAction(args: Array<Any?>, runtime: TaskRuntime): AppletResult {
        val start = args.firstOrNull() as? Int
        val end = args.getOrNull(1) as? Int
        if (start == null || end == null || start > end) {
            return AppletResult.EMPTY_FAILURE
        }
        val (startHour, startMin, startSec) = IntValueUtil.parseTime(start)
        val (endHour, endMin, endSec) = IntValueUtil.parseTime(end)
        val startMills = startHour * 3600_000L + startMin * 60_000L + startSec * 1_000L
        val endMills = endHour * 3600_000L + endMin * 60_000L + endSec * 1_000L
        randomMillis = Random.nextLong(startMills, endMills + 1)
        return AppletResult.succeeded(randomMillis)
    }

    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (which) {
            0 -> randomMillis
            else -> null
        }
    }
}