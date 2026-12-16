/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.base

import top.xjunz.tasker.engine.runtime.PageIdentityProvider
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * A control flow that runs its body at most once **per page (activity/window)**.
 *
 * The body executes the first time control reaches it while the current page is unchanged, and is
 * skipped on later passes of that same page. Moving to another page clears the record, so that
 * page (or any other page) runs it once again.
 *
 * Typical use: a task that polls while sitting on one screen — the polling loop must not repeat
 * the "do this once when you see this page" body on every iteration.
 *
 * State lives in the task's own registry, keyed by this flow instance, so it is released with the
 * task and never leaks between tasks. The page identity is supplied by
 * [top.xjunz.tasker.engine.runtime.PageIdentityProvider], which the app layer installs; the engine
 * must not depend on the service layer.
 *
 * @author chenyubo10665 2026/11/06
 */
open class OncePerPage : ControlFlow() {

    override var relation: Int = REL_ANYWAY
        set(value) {
            check(value == REL_ANYWAY)
            field = REL_ANYWAY
        }

    /** A stable key identifying this flow instance inside the task's registry. */
    private val marker = Any()

    override fun shouldBeSkipped(runtime: TaskRuntime): Boolean {
        val page = PageIdentityProvider.currentPage() ?: return false
        val store = runtime.attachingTask.registry
        val seenOn = store[marker.hashCode()] as? String
        if (seenOn == page) {
            runtime.trace("OncePerPage: skipped, already ran on $page")
            return true
        }
        store.put(marker.hashCode(), page)
        return false
    }
}
