/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.util.IntValueUtil
import top.xjunz.tasker.task.event.PollEventDispatcher
import java.util.Calendar

/**
 * Matches once when the wall clock reaches the specified time of day
 * (accuracy: one minute), driven by the per-second [Event.EVENT_ON_TICK].
 *
 * @author xjunz 2024/11/10
 */
class ToSpecifiedTimeFilter : Applet() {

    private val consumedMinutes = mutableSetOf<Long>()

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val tick = runtime.events?.find {
            it.type == Event.EVENT_ON_TICK
        } ?: return AppletResult.EMPTY_FAILURE
        val tickTimeMillis: Long = tick.getExtra(PollEventDispatcher.EXTRA_TICK_TIME_MILLS)
        val target = values.values.firstOrNull() as? Int
            ?: return AppletResult.EMPTY_FAILURE
        val calendar = Calendar.getInstance().apply {
            timeInMillis = tickTimeMillis
        }
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val (targetHour, targetMinute) = IntValueUtil.parseTime(target)
        if (hour == targetHour && minute == targetMinute) {
            val key = tickTimeMillis / 60_000
            if (consumedMinutes.add(key)) {
                return AppletResult.EMPTY_SUCCESS
            }
        }
        return AppletResult.EMPTY_FAILURE
    }
}