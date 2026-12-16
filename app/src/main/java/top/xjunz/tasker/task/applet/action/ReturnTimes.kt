/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import top.xjunz.tasker.engine.applet.action.ArgumentAction
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.Loop
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * Exits the N-th enclosing loop, defaulting to the innermost one.
 * N = 1 means the current loop; larger values skip outer loops.
 *
 * @author xjunz 2024/11/10
 */
class ReturnTimes : ArgumentAction() {

    override suspend fun doAction(args: Array<Any?>, runtime: TaskRuntime): AppletResult {
        val times = (args.firstOrNull() as? Int ?: 1).coerceAtLeast(1)
        var loop = runtime.currentLoop
        repeat(times - 1) {
            var current: Flow? = loop
            while (current != null && current !is Loop) {
                current = current.parent
            }
            loop = current as? Loop
        }
        loop?.shouldBreak = true
        return AppletResult.EMPTY_SUCCESS
    }
}