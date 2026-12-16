/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow.ref

import android.graphics.Rect
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.util.IntValueUtil

/**
 * Exposes the matched rectangle of an image criterion to subsequent rules.
 *
 * - which 0: the [Rect] itself (image region)
 * - which 1: the center coordinate (composed X/Y), matching the result
 *   semantics of [UiObjectReferent] so "click at coordinate" rules can
 *   consume it directly.
 *
 * @author xjunz 2024/02/01
 */
class ImageReferent(private val rect: Rect) : Referent {

    private val centerCoordinate: Int by lazy {
        IntValueUtil.composeXY(rect.centerX(), rect.centerY())
    }

    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        val value = when (which) {
            0 -> rect
            1 -> centerCoordinate
            else -> super.getReferredValue(which, runtime)
        }
        logcat("ImageReferent: referred which=$which value=$value")
        return value
    }
}
