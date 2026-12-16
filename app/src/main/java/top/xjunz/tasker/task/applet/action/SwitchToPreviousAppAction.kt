/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import kotlinx.coroutines.delay
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.bridge.ActivityManagerBridge
import top.xjunz.tasker.engine.applet.action.Action
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService
import top.xjunz.tasker.task.runtime.PreviousAppRecorder
import top.xjunz.tasker.task.runtime.armPreviousAppRecorder
import top.xjunz.tasker.task.runtime.previousAppRecorder

/**
 * 「返回之前的应用程序」 (`0x0030` / `switchToPreviousApp`).
 *
 * Two things were wrong with the old implementation, and both made the action look like it did
 * nothing until a later step appeared to fix it:
 *
 *  1. It ran `am task move-to-back`, which only pushes the *current* task back. Nothing comes
 *     forward, so with no other app waiting the screen does not change at all.
 *  2. It was created with `emptyArgOptimisticAction`, which always returns `true`, and
 *     `execShellCmd` returns as soon as the binder call is written. So the action reported success
 *     before anything happened, and the next step (「延迟 5 秒」) started immediately — which is
 *     why the switch appeared to happen *after* the delay instead of before it.
 *
 * This implementation therefore:
 *
 *  * switches to a **concrete target package** — the one recorded by [PreviousAppRecorder] for
 *    this launch (`A -> B` while the task runs means "go back to `A`");
 *  * **waits** until the foreground package really is that target (polling with a bounded
 *    timeout), and only then returns success. A switch that cannot be confirmed returns failure,
 *    so the following steps are correctly gated on it instead of racing it.
 *
 * Requires the privileged (Shizuku) process: [ActivityManagerBridge.execShellForOutput] goes
 * through the UiAutomation shell, and the registry marks this option `.shizukuOnly()`.
 *
 * @author chenyubo10665 2026/11/29
 */
class SwitchToPreviousAppAction : Action() {

    /** This action needs the per-launch "previous app" memory armed from task start. */
    override val requiresPreviousAppRecording: Boolean get() = true

    /**
     * Arm the recorder for this launch.
     *
     * Reached from `XTask.prepareRuntime` only when the task actually contains this action, so a
     * task without it never tracks anything. The package in the foreground *now* is the app the
     * task starts in — seeding it means "go back" already has an answer before any transition.
     */
    override suspend fun prepareRuntime(runtime: TaskRuntime) {
        runtime.armPreviousAppRecorder(currentForegroundPackage())
    }

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val recorder = runtime.previousAppRecorder()
        // Defensive: a launch should have armed this in prepareRuntime. If it did not (e.g. the
        // flow was reached by a path that bypassed it), arm now rather than silently doing nothing.
        val active = recorder ?: runtime.armPreviousAppRecorder(currentForegroundPackage())
        val target = active.target
        if (target.isNullOrEmpty()) {
            // Nothing has been left yet: the task has stayed in the app it started in, so there is
            // no "previous application" to return to. Failing (instead of a fake success) is what
            // lets the rule body see that nothing switched.
            logcat(
                "SwitchToPreviousApp: no previous app recorded " +
                        "title=${runtime.attachingTask.title}"
            )
            return AppletResult.EMPTY_FAILURE
        }
        val before = currentForegroundPackage()
        if (before == target) {
            logcat("SwitchToPreviousApp: already in $target, nothing to do")
            return AppletResult.EMPTY_SUCCESS
        }
        // Try the two real foreground switches, cheapest/most faithful first. Both are blocking
        // shell commands (`am`), so the process has actually been asked before we verify.
        val issued = ActivityManagerBridge.moveAppTaskToFrontBlocking(target) ||
                ActivityManagerBridge.startPackageBlocking(target)
        val switched = issued && awaitForeground(target)
        logcat(
            "SwitchToPreviousApp: before=$before target=$target issued=$issued " +
                    "switched=$switched after=${currentForegroundPackage()} " +
                    "transitions=${active.transitions} title=${runtime.attachingTask.title}"
        )
        return if (switched) AppletResult.EMPTY_SUCCESS else AppletResult.EMPTY_FAILURE
    }

    /**
     * Poll until the foreground package is [target], or give up.
     *
     * This is what makes the action *ordered* with respect to the steps after it: the task cannot
     * advance to 「延迟」 / 「回桌面」 until the switch has actually landed. A confirmed switch returns
     * immediately (usually within one or two polls); an unconfirmed one costs at most
     * [SWITCH_TIMEOUT_MILLIS].
     */
    private suspend fun awaitForeground(target: String): Boolean {
        val deadline = System.currentTimeMillis() + SWITCH_TIMEOUT_MILLIS
        while (true) {
            if (currentForegroundPackage() == target) return true
            if (System.currentTimeMillis() >= deadline) return false
            delay(POLL_INTERVAL_MILLIS)
        }
    }

    /**
     * The package currently in the foreground, or `null` when it cannot be read.
     *
     * Deliberately the same source the rest of the app treats as authoritative for liveness
     * (`rootInActiveWindow`), with the dispatcher's cached package as a fallback so a ROM that
     * refuses the root still gets a chance.
     */
    private fun currentForegroundPackage(): String? {
        return runCatching {
            currentService.uiAutomatorBridge.uiAutomation.rootInActiveWindow
                ?.packageName?.toString()?.takeIf { it.isNotEmpty() }
        }.getOrNull() ?: runCatching {
            currentService.getCurrentComponentInfo().packageName?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    companion object {

        /**
         * How long to wait for the switch to become visible before reporting failure.
         *
         * One second is enough for a warm task move-to-front on every device seen, and short
         * enough that a genuinely impossible switch does not stall the whole rule.
         */
        const val SWITCH_TIMEOUT_MILLIS = 1000L

        /** Poll interval while waiting; small enough for a 1 s budget to get ~20 samples. */
        const val POLL_INTERVAL_MILLIS = 50L
    }
}
