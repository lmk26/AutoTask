/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskScopedMemory
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Per-launch memory of the most recently *entered* application, for 「返回之前的应用程序」
 * (`0x0030` / `switchToPreviousApp`).
 *
 * ### Why this exists
 *
 * The action used to run `am task move-to-back`, which only pushes the current task to the back.
 * Nothing then comes forward, so it looked like "no effect" — the user saw the following
 * 「回桌面」 do the switching instead. Returning to the previous *app* needs a target package, and
 * the platform does not hand one out: `am task move-to-front` / `am start` both require it. So the
 * task has to remember where it came from while it runs.
 *
 * ### What it records
 *
 * The **most recently entered package**: on every transition into a package different from the one
 * currently known, the package being *left* becomes the "previous app". For `A -> B`, entering `B`
 * records `A`; the action then returns to `A` while sitting in `B`.
 *
 * Same-package activity changes do not count: [onForegroundPackageChanged] is only ever fed real
 * **package** changes (from `A11yEventDispatcher.dispatchPackageChange`, the one place that has
 * already proven the package changed), so `A/Act1 -> A/Act2` never touches the memory.
 *
 * ### Lifetime (the part the user asked for)
 *
 * A recorder exists **only for a launch of a task that actually contains the action** — arming
 * happens in [armPreviousAppRecorder], reached only from `XTask.prepareRuntime` →
 * `findPreviousAppRecorder()`. It is created at task start (the earliest point at which "the app
 * the user is in" is still the answer for an action reached much later), and released by [release]
 * through [TaskRuntime.registerRecycleCleanup], so it dies with that launch whether it succeeded,
 * failed or was cancelled. Nothing is global or resident: a task without the action never allocates
 * one, and no recorder outlives its run.
 *
 * Not thread-safe by itself (same contract as
 * [top.xjunz.tasker.engine.runtime.TaskScopedMemory]): it is only touched while its own launch
 * runs, and resident launches of one task are single-flight at startup. The set of *armed*
 * recorders is the one shared structure, and it only ever holds currently-running launches.
 *
 * @author chenyubo10665 2026/11/29
 */
class PreviousAppRecorder {

    /** The package that was in the foreground before the most recent package change. */
    private var previousPackage: String? = null

    /** The package believed to be in the foreground right now. */
    private var currentPackage: String? = null

    /** Whether [release] has run; a late event must not resurrect a released recorder. */
    @Volatile
    private var released = false

    /** Number of real package transitions observed (asserted by the verification suite). */
    @Volatile
    var transitions = 0
        private set

    /** The package to go back to, or `null` when nothing has been left yet. */
    val target: String? get() = if (released) null else previousPackage

    val isReleased: Boolean get() = released

    /**
     * Seed the memory with the package the task started in, so the app the task began in is
     * already the answer before any transition is observed.
     */
    fun seed(packageName: String?) {
        if (released) return
        val pkg = packageName?.takeIf { it.isNotEmpty() } ?: return
        if (currentPackage == null) currentPackage = pkg
    }

    /**
     * Feed one **package** transition. Returns `true` when this call changed the memory.
     *
     * The caller must only pass real package changes; an activity change inside one package is not
     * an entry into another application and must not be reported here.
     */
    fun onForegroundPackageChanged(packageName: String?): Boolean {
        if (released) return false
        val pkg = packageName?.takeIf { it.isNotEmpty() } ?: return false
        if (pkg == currentPackage) return false
        // Leaving `current` — that is the app to come back to.
        previousPackage = currentPackage
        currentPackage = pkg
        transitions++
        return true
    }

    /** Release the memory. Idempotent; the recorder is unusable afterwards. */
    fun release() {
        released = true
        previousPackage = null
        currentPackage = null
        armedRecorders.remove(this)
    }

    override fun toString(): String =
        "PreviousAppRecorder(previous=$previousPackage current=$currentPackage " +
                "transitions=$transitions released=$released)"

    companion object {

        /**
         * Registry slot in the task's own registry. The task registry is a `SparseArray<Any>` and
         * lives as long as the `XTask`, which is exactly the lifetime wanted here.
         */
        const val SLOT: Int = 0x5052_4556 // "PREV"

        /**
         * Recorders armed by currently-running launches. Empty whenever no task containing the
         * action is running, so the notification below costs nothing in the normal case.
         */
        private val armedRecorders = CopyOnWriteArrayList<PreviousAppRecorder>()

        /** Register an armed recorder (called from [armPreviousAppRecorder] only). */
        internal fun onArmed(recorder: PreviousAppRecorder) {
            armedRecorders.addIfAbsent(recorder)
        }

        /**
         * Notify every armed recorder of a genuine **foreground package** change.
         *
         * Called by `A11yEventDispatcher` at the one place that has already proven the package
         * changed; same-package activity changes take a different branch there and never reach
         * this method, so they can never be mistaken for "entering another app".
         */
        fun onForegroundPackageChanged(packageName: String?) {
            if (armedRecorders.isEmpty()) return
            for (recorder in armedRecorders) recorder.onForegroundPackageChanged(packageName)
        }

        /** How many recorders are currently armed — observable proof for check A. */
        val armedCount: Int get() = armedRecorders.size

        /** Test seam: drop every armed recorder. */
        internal fun resetArmed() {
            armedRecorders.forEach { it.released = true }
            armedRecorders.clear()
        }
    }
}

/**
 * Arm the recorder for this launch. Called from the task's `prepareRuntime`, so only a task that
 * contains 「返回之前的应用程序」 ever calls it.
 *
 * Idempotent per launch: a second call reuses the recorder already armed.
 *
 * @param currentPackage the package in the foreground right now (the app the task starts in), or
 *        `null` when it cannot be determined.
 */
fun TaskRuntime.armPreviousAppRecorder(currentPackage: String?): PreviousAppRecorder {
    previousAppRecorder()?.let { return it }
    val recorder = PreviousAppRecorder()
    recorder.seed(currentPackage)
    TaskScopedMemory.slot(this, PreviousAppRecorder.SLOT) { recorder }
    PreviousAppRecorder.onArmed(recorder)
    // Release with the launch itself, whatever its verdict (success, failure, cancel).
    registerRecycleCleanup { releasePreviousAppRecorder() }
    logcat(
        "PreviousAppRecorder: armed title=${attachingTask.title} " +
                "startPackage=$currentPackage"
    )
    return recorder
}

/**
 * The recorder armed for this launch, or `null` when this launch did not arm one.
 *
 * Read-only: never creates a recorder, so merely executing a task cannot start tracking.
 */
fun TaskRuntime.previousAppRecorder(): PreviousAppRecorder? {
    // A recycled runtime is no longer attached; "no recorder" is the honest answer there, and it
    // keeps callers free of a require-not-null exception on a finished launch.
    return runCatching {
        TaskScopedMemory.peek<PreviousAppRecorder>(this, PreviousAppRecorder.SLOT)
    }.getOrNull()
}

/**
 * Release this launch's recorder, if one was armed. Safe to call for a runtime that never armed one
 * (nothing happens). Idempotent.
 */
fun TaskRuntime.releasePreviousAppRecorder() {
    val recorder = previousAppRecorder() ?: return
    TaskScopedMemory.clear(this, PreviousAppRecorder.SLOT)
    recorder.release()
    val title = runCatching { attachingTask.title }.getOrDefault("?")
    logcat("PreviousAppRecorder: released title=$title")
}
