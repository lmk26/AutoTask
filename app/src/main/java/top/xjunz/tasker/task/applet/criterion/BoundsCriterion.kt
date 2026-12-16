/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.tasker.task.runtime.PrivilegedTraceLog
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.task.applet.util.NumberRangeUtil
import top.xjunz.tasker.task.applet.value.Distance

/**
 * @author xjunz 2022/09/27
 */
class BoundsCriterion<T : Any>(
    val direction: Int,
    private val bounds: (target: T, scope: Int, unit: Int) -> Float
) : Criterion<T, Distance>() {

    override suspend fun matchTarget(target: T, value: Distance): AppletResult {
        val computed = bounds(target, value.scope, value.unit)
        val ok = NumberRangeUtil.contains(value.rangeStart, value.rangeEnd, computed)
        if (ok != true) {
            PrivilegedTraceLog.log(
                "BoundsCriterion: dir=$direction scope=${value.scope} unit=${value.unit} " +
                "range=[${value.rangeStart}..${value.rangeEnd}] computed=$computed ok=$ok"
            )
        }
        return AppletResult.resultOf(computed) {
            NumberRangeUtil.contains(value.rangeStart, value.rangeEnd, it) == true
        }
    }

    override fun serializeArgumentToString(which: Int, rawType: Int, arg: Any): String {
        val composed = when (arg) {
            is Distance -> arg.compose()
            is Long -> arg
            is Number -> arg.toLong()
            else -> 0L
        }
        return composed.toString(16)
    }

    override fun deserializeArgumentFromString(which: Int, rawType: Int, src: String): Any {
        return Distance.parse(src.toLong(16))
    }
}