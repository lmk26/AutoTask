/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import android.os.SystemClock
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskRuntime.Companion.obtainTaskRuntime
import top.xjunz.tasker.engine.runtime.ValueRegistry
import top.xjunz.tasker.engine.task.EventDispatcher
import top.xjunz.tasker.engine.task.TaskManager
import top.xjunz.tasker.engine.task.TaskScheduler
import top.xjunz.tasker.engine.task.ResidentLaunchLease
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.service.isPremium
import top.xjunz.tasker.task.applet.criterion.observeForegroundEntry
import kotlin.coroutines.CoroutineContext
import kotlin.system.exitProcess

/**
 * @author xjunz 2022/08/05
 */
class ResidentTaskScheduler(private val taskManager: TaskManager<*, *>) : EventDispatcher.Callback,
    TaskScheduler<Array<Event>>() {

    companion object {
        const val MAX_ENABLED_RESIDENT_TASKS_FOR_NON_PREMIUM_USER = 3

        /** Age limit for the existing pure-content backlog policy. */
        const val STALE_CONTENT_CHANGED_THRESHOLD_MS = 500L
    }

    /**
     * Classifies pure content batches by their oldest known age. Mixed event types,
     * unknown timestamps and inconsistent clocks fail open. Applied per task below:
     * live entry tasks may still observe current foreground, not stale event content.
     */
    private fun dropStaleContentChanged(events: Array<Event>): Boolean {
        if (events.isEmpty()) return false
        if (events.any { it.type != Event.EVENT_ON_CONTENT_CHANGED }) return false
        val now = SystemClock.uptimeMillis()
        var oldestAge = -1L
        for (event in events) {
            if (event.timestamp <= 0L) return false
            val age = now - event.timestamp
            // A clock jump or a timestamp from a different base: not provably stale.
            if (age < 0L) return false
            if (age > oldestAge) oldestAge = age
        }
        if (oldestAge <= STALE_CONTENT_CHANGED_THRESHOLD_MS) return false
        return true
    }

    override val taskType: Int = XTask.TYPE_RESIDENT

    override val coroutineContext: CoroutineContext =
        Dispatchers.Default + CoroutineName("ResidentTaskScope") + SupervisorJob()

    override fun suppressAll() {
        taskManager.getEnabledResidentTasks().forEach {
            it.halt(false)
        }
    }

    /**
     * The packages carried by [events], for the coarse relevance filter in [scheduleTasks].
     *
     * Events that do not name a package (tick, screen-on/off, battery, keyguard, manual
     * trigger, ...) contribute nothing, so the set can legitimately be empty — and an empty
     * set must **not** filter anything out (see [shouldSkipForPackages]).
     */
    private fun eventPackagesOf(events: Array<Event>): Set<String> {
        val packages = LinkedHashSet<String>(events.size)
        for (event in events) {
            event.componentInfo.packageName?.takeIf { it.isNotEmpty() }?.let(packages::add)
        }
        return packages
    }

    /** Coarse relevance only. Null scope and package-less batches always pass. */
    private fun shouldSkipForPackages(
        required: Set<String>?,
        eventPackages: Set<String>
    ): Boolean {
        if (required == null) return false
        if (eventPackages.isEmpty()) return false
        return required.none { it in eventPackages }
    }

    /** Only proven pure-event constraints may skip a batch. Null/empty are fail-open. */
    private fun shouldSkipForEventType(required: Set<Int>?, events: Array<Event>): Boolean {
        // Unscoped: never skip (see above — null is "any type", not "no type").
        if (required == null) return false
        // Empty batch: never skip, its origin is unknown.
        if (events.isEmpty()) return false
        // Any matching type in the batch means the task may legitimately trigger now.
        return events.none { it.type in required }
    }

    override fun scheduleTasks(
        tasks: List<XTask>,
        arg: Array<Event>,
        listener: XTask.TaskStateListener?
    ) {
        if (isSuppressed) return
        val staleContentChanged = dropStaleContentChanged(arg)
        val registry = ValueRegistry()
        // Which event type decides throttling for this batch. A batch carrying any one-shot
        // event is never throttled; only pure content-change batches are (see XTask.isOverheat).
        val throttleType = XTask.throttleEventTypeOf(arg)
        // Lazily computed, at most once per batch, and only when some task actually declares
        // a package scope — unscoped tasks (the common case) never pay for it.
        var eventPackages: Set<String>? = null
        // The types carried by this batch, or null when no task needed them yet. Computed at
        // most once per batch and only for tasks that declared an event-type scope.
        var batchTypes: Set<Int>? = null
        for (task in tasks) {
            check(task.metadata.taskType == taskType) {
                "Unsupported task type!"
            }
            // Stale content is not a current-content trigger. A live entry gate instead
            // reads CURRENT foreground on the worker, so even this batch must be admitted.
            if (staleContentChanged && !task.hasForegroundEntryGate()) {
                privLog("ResidentTaskScheduler: drop stale contentChanged ${task.metadata.title}")
                continue
            }
            if (!task.isExecuting || task.isSuspending) {
                // Both analysis axes are fail-open for live entry tasks.
                val required = task.requiredPackages()
                if (required != null) {
                    val pkgs = eventPackages ?: eventPackagesOf(arg).also { eventPackages = it }
                    if (shouldSkipForPackages(required, pkgs)) {
                        privLog(
                            "ResidentTaskScheduler: skip ${task.metadata.title} " +
                                    "(event pkgs=$pkgs not in $required)"
                        )
                        continue
                    }
                }
                // Pure event gates retain their event-type constraint; type-1 entry gates
                // and package-scoped entry gates use shared live edge memory instead.
                val requiredTypes = task.requiredEventTypes()
                if (requiredTypes != null) {
                    if (shouldSkipForEventType(requiredTypes, arg)) {
                        val types = batchTypes
                            ?: arg.mapTo(LinkedHashSet(arg.size)) { it.type }
                                .also { batchTypes = it }
                        privLog(
                            "ResidentTaskScheduler: skip ${task.metadata.title} " +
                                    "(event types=$types not in $requiredTypes)"
                        )
                        continue
                    }
                }
                val argHash = arg.contentHashCode()
                // Too hot, do not touch it now!
                if (task.isOverheat(argHash, throttleType)) {
                    privLog(
                        "ResidentTaskScheduler: task OVERHEAT, skip ${task.metadata.title} " +
                                "type=$throttleType"
                    )
                    continue
                }
                // Reserve BEFORE enqueue. Retain each pending batch for ordinary admission
                // after this worker completes; never discard a unique legal wakeup during Binder.
                val token = task.reserveResidentLaunch { pendingToken ->
                    task.retryResidentLaunch(pendingToken) {
                        if (!isSuppressed && isActive && taskManager.getEnabledResidentTasks().any { it === task }) {
                            scheduleTasks(listOf(task), arg, listener)
                        }
                    }
                }
                if (token == null) {
                    task.getRuntime()?.onNewEvents(arg)
                    continue
                }
                try {
                    privLog("ResidentTaskScheduler: launching ${task.metadata.title} executing=${task.isExecuting}")
                    val worker = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                        var runtime: TaskRuntime? = null
                        var handedToTask = false
                        try {
                            if (isSuppressed || !task.canLaunchResident(token)
                                || taskManager.getEnabledResidentTasks().none { it === task }
                                || task.flow?.isEnabled == false
                            ) {
                                if (!isSuppressed && taskManager.getEnabledResidentTasks().any { it === task }) {
                                    task.forwardResidentEvents(token, arg)
                                }
                                return@launch
                            }
                            val prepared = obtainTaskRuntime(task, registry, arg)
                            runtime = prepared
                            val scope = if (arg.isNotEmpty()
                                && arg.all { it.type == Event.EVENT_ON_CONTENT_CHANGED }
                            ) task.contentChangeCurrentAppScope() else null
                            if (scope != null) {
                                // Only a strict active root is evidence for a hard skip. Memo
                                // foreground may instead be an entered-event/cache fallback.
                                val live = prepared.observeForegroundEntry().livePackage
                                if (live != null && live != scope.packageName) return@launch
                            }
                            // A slow root query may outlive disable/halt/pause or another
                            // runtime's activation. Recheck AFTER it, before XTask's atomic commit.
                            if (!prepared.isActive || isSuppressed || !task.canLaunchResident(token)
                                || taskManager.getEnabledResidentTasks().none { it === task }
                                || task.flow?.isEnabled == false
                            ) {
                                if (!isSuppressed && taskManager.getEnabledResidentTasks().any { it === task }) {
                                    task.forwardResidentEvents(token, arg)
                                }
                                return@launch
                            }
                            handedToTask = true // XTask always recycles, including early rejection.
                            task.launch(prepared, token, listener, argHash)
                        } finally {
                            if (!handedToTask) runtime?.recycle()
                            task.releaseResidentLaunch(token)
                        }
                    }
                    // Completion covers cancel-before-body and retries retained ORIGINAL batches.
                    worker.invokeOnCompletion { finishResidentLaunch(task, token) }
                    task.bindResidentLaunch(token) { worker.cancel() }
                    worker.start()
                } catch (t: Throwable) {
                    // Includes a failure before the lazy worker/callback can be constructed.
                    finishResidentLaunch(task, token)
                    throw t
                }
            } else {
                privLog("ResidentTaskScheduler: task already executing, forward events ${task.metadata.title}")
                task.getRuntime()?.onNewEvents(arg)
            }
        }
    }

    private fun finishResidentLaunch(task: XTask, token: ResidentLaunchLease.Token) {
        task.finishResidentLaunch(token).forEach { retry ->
            runCatching(retry).onFailure { logcat(it.stackTraceToString()) }
        }
    }

    private fun getResidentTasks(): List<XTask> {
        val tasks = taskManager.getEnabledResidentTasks()
        if (!isPremium && tasks.size > MAX_ENABLED_RESIDENT_TASKS_FOR_NON_PREMIUM_USER) {
            exitProcess(-1)
        }
        return tasks
    }

    override fun onEvents(events: Array<Event>) {
        privLog("ResidentTaskScheduler: onEvents types=${events.map { it.type }}")
        val tasks = getResidentTasks()
        privLog("ResidentTaskScheduler: resident tasks=${tasks.size}")
        scheduleTasks(tasks, events, listener)
    }

    private fun privLog(msg: String) {
        logcat(msg)
        PrivilegedTraceLog.log(msg)
    }

    private val listener = object : XTask.TaskStateListener {
        override fun onTaskStarted(runtime: TaskRuntime) {
            super.onTaskStarted(runtime)
            logcat("\n\n")
            logcat("******** $runtime Started[${Thread.currentThread()}] ********")
        }

        override fun onTaskError(runtime: TaskRuntime, t: Throwable) {
            super.onTaskError(runtime, t)
            logcat(t.stackTraceToString())
            logcat("-------- $runtime Error --------")
        }

        override fun onTaskFailure(runtime: TaskRuntime) {
            super.onTaskFailure(runtime)
            logcat("-------- $runtime Failure --------")
        }

        override fun onTaskSuccess(runtime: TaskRuntime) {
            super.onTaskSuccess(runtime)
            logcat("-------- $runtime Success --------")
        }

        override fun onTaskCancelled(runtime: TaskRuntime) {
            super.onTaskCancelled(runtime)
            logcat("-------- $runtime Cancelled --------")
        }
    }
}