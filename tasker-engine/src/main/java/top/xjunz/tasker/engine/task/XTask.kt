/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.task

import android.os.Parcel
import android.os.Parcelable
import android.os.SystemClock
import android.util.SparseArray
import androidx.annotation.IntRange
import androidx.core.text.parseAsHtml
import kotlinx.coroutines.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import top.xjunz.shared.ktx.md5
import top.xjunz.shared.trace.debugLogcat
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.tasker.engine.applet.base.*
import top.xjunz.tasker.engine.applet.factory.AppletFactory
import top.xjunz.tasker.engine.dto.toDTO
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.ForegroundEntryState
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.ValueRegistry
import java.util.*
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * The abstraction of an automation task.
 *
 * **XTask** is the abbr. of "XJUNZ-TASK", rather cool isn't it? :)
 *
 * @author xjunz 2022/07/12
 */
class XTask : ValueRegistry() {

    companion object {

        const val TYPE_RESIDENT = 0
        const val TYPE_ONESHOT = 1

        /**
         * Throttle window for repetitive, high-frequency events.
         *
         * This used to be a single 100 ms window for *every* event, which silently dropped
         * ~55% of real triggers on content-heavy screens (measured on a OnePlus PLK110 /
         * Android 17: 41 of 74 launches were skipped as "OVERHEAT"): one screenshot-like
         * camera preview emits dozens of content-changed events per second, so a task gated
         * on "when in this app" lost most of its chances and appeared to fail randomly.
         *
         * Throttling is still applied — an unthrottled resident task repeats forever and
         * cannot be stopped (see HANDOFF). It is now scaled per event type instead:
         * content changes keep a short window, one-shot events are effectively exempt.
         */
        const val RATE_LIMIT = 100

        /**
         * Throttle window for [Event.EVENT_ON_CONTENT_CHANGED], which can fire many times
         * per second while a screen animates. 300 ms still coalesces bursts (and keeps the
         * resident-task runaway protection) while leaving the trigger responsive.
         */
        const val RATE_LIMIT_CONTENT_CHANGED = 300
        const val MAX_SNAPSHOT_COUNT = 10

        /**
         * Pick the event type that should drive the throttle decision for a dispatched batch.
         *
         * A batch can carry several events at once (e.g. `[pkgEntered, pkgExited, newWindow]`).
         * Any one-shot event in it means the task may legitimately trigger now, so the batch
         * must not be throttled: the most permissible type wins. Only a batch made *entirely*
         * of content changes is subject to the content-change window.
         *
         * @return a one-shot type when the batch contains one,
         *         [Event.EVENT_ON_CONTENT_CHANGED] when the batch is pure content changes,
         *         or `null` for an empty batch (whose origin is unknown, so the conservative
         *         legacy window is kept).
         */
        fun throttleEventTypeOf(events: Array<out Event>?): Int? {
            if (events.isNullOrEmpty()) return null
            events.firstOrNull { it.type != Event.EVENT_ON_CONTENT_CHANGED }
                ?.let { return it.type }
            return Event.EVENT_ON_CONTENT_CHANGED
        }

    }

    /**
     * Whether the task is traversing its [flow].
     */
    val isExecuting get() = currentRuntime?.isActive == true

    /**
     * Whether the task is in suspension state. The suspension can be interrupted.
     */
    val isSuspending get() = currentRuntime?.isSuspending == true

    inline val title get() = metadata.title

    inline val checksum get() = metadata.checksum

    internal val snapshots = ConcurrentLinkedDeque<TaskSnapshot>()

    inline val isOneshot get() = metadata.taskType == TYPE_ONESHOT

    inline val isResident get() = metadata.taskType == TYPE_RESIDENT

    var flow: RootFlow? = null

    var previousArgumentHash = -1

    val foregroundEntryState = ForegroundEntryState()

    private val residentLaunchLease = ResidentLaunchLease()

    fun reserveResidentLaunch(retryOnPending: ((ResidentLaunchLease.Token) -> Unit)? = null): ResidentLaunchLease.Token? = synchronized(this) {
        if (isPaused || (isExecuting && !isSuspending)) null else residentLaunchLease.reserve(retryOnPending)
    }

    fun canLaunchResident(token: ResidentLaunchLease.Token): Boolean = synchronized(this) {
        residentLaunchLease.isCurrent(token) && !isPaused && (!isExecuting || isSuspending)
    }

    fun bindResidentLaunch(token: ResidentLaunchLease.Token, cancel: () -> Unit) {
        residentLaunchLease.bind(token, cancel)
    }

    fun releaseResidentLaunch(token: ResidentLaunchLease.Token) {
        residentLaunchLease.release(token)
    }

    fun finishResidentLaunch(token: ResidentLaunchLease.Token): List<() -> Unit> = residentLaunchLease.finish(token)

    /** Generation check and deferred readmission share halt/pause's lock. No Binder here. */
    fun retryResidentLaunch(token: ResidentLaunchLease.Token, retry: () -> Unit) {
        synchronized(this) {
            if (residentLaunchLease.isCurrentGeneration(token) && !isPaused && flow?.isEnabled != false) retry()
        }
    }

    /** An obsolete worker must never replace a newer generation's waiting batch. */
    fun forwardResidentEvents(token: ResidentLaunchLease.Token, events: Array<Event>) {
        synchronized(this) {
            if (residentLaunchLease.isCurrent(token) && !isPaused && flow?.isEnabled != false) {
                currentRuntime?.onNewEvents(events)
            }
        }
    }

    private fun findForegroundEntryGate(applet: Applet?, depth: Int = 0): Applet? {
        if (applet == null || !applet.isEnabled) return null
        if (applet.requiresForegroundEntryObservation) return applet
        if (applet is Flow && depth <= Applet.MAX_FLOW_NESTED_DEPTH) {
            for (child in applet) findForegroundEntryGate(child, depth + 1)?.let { return it }
        }
        return null
    }

    fun hasForegroundEntryGate(): Boolean = findForegroundEntryGate(flow) != null

    /**
     * Find the first enabled applet that needs the task's "previous app" memory armed for this
     * launch (「返回之前的应用程序」's action). Mirrors [findForegroundEntryGate], but on a
     * separate flag so that arming the recorder never relaxes the scheduler's package/event
     * scoping the way an entry *gate* legitimately does.
     */
    private fun findPreviousAppRecorder(applet: Applet?, depth: Int = 0): Applet? {
        if (applet == null || !applet.isEnabled) return null
        if (applet.requiresPreviousAppRecording) return applet
        if (applet is Flow && depth <= Applet.MAX_FLOW_NESTED_DEPTH) {
            for (child in applet) findPreviousAppRecorder(child, depth + 1)?.let { return it }
        }
        return null
    }

    /**
     * Whether this task contains an action that needs the "previous app" memory. Only such a
     * task ever arms that recorder — every other task pays neither the tracking nor the memory.
     */
    fun hasPreviousAppRecorder(): Boolean = findPreviousAppRecorder(flow) != null

    /** Runs on the launch worker, before OR short-circuiting, also for non-scheduler launches. */
    suspend fun prepareRuntime(runtime: TaskRuntime) {
        findForegroundEntryGate(flow)?.prepareRuntime(runtime)
        // Arm the per-launch "previous app" memory only for a task that actually contains the
        // action. prepareRuntime (not the action's own apply) is the hook because the memory has
        // to start recording from the *task start*, not from the moment the action runs: the
        // app to return to is usually left before that action is reached.
        findPreviousAppRecorder(flow)?.prepareRuntime(runtime)
    }

    /**
     * Cache of the package names this task is scoped to, as computed by
     * `XTask.requiredPackages()` (app side — the applet types live in the app module).
     *
     * `null` with [isRequiredPackagesComputed] `== true` means "no package scope at all",
     * which is *not* the same as an empty set: an unscoped task must be woken by every
     * event. The cache is per instance and is dropped together with the instance, so
     * editing a task (which rebuilds the [XTask]) cannot leave a stale value behind.
     *
     * `@Volatile`: `scheduleTasks` may be entered from more than one coroutine, and a
     * recompute is harmless while a torn read would not be. The pair is only ever
     * published as "flag last", so a reader either recomputes or sees a complete value.
     */
    @Volatile
    var requiredPackagesCache: Set<String>? = null

    /**
     * Whether [requiredPackagesCache] already holds a computed value (which may be `null`).
     *
     * @see requiredPackagesCache
     */
    @Volatile
    var isRequiredPackagesComputed: Boolean = false

    /**
     * Cache of the event types this task reacts to, as computed by
     * `XTask.requiredEventTypes()` (app side — the applet types live in the app module).
     *
     * Same contract as [requiredPackagesCache] on a different axis: `null` together with
     * [isRequiredEventTypesComputed] `== true` means "not scoped to any event type", which is
     * *not* an empty set — such a task must be woken by every event exactly as before.
     *
     * Pure event gates can reject unrelated ticks. Live entry gates cannot be constrained
     * on either analysis axis; their per-task entry memory suppresses repeated actions.
     *
     * `@Volatile` for the same reason as [requiredPackagesCache]: `scheduleTasks` may be
     * entered from more than one coroutine, and the pair is only ever published flag-last.
     */
    @Volatile
    var requiredEventTypesCache: Set<Int>? = null

    /**
     * Whether [requiredEventTypesCache] already holds a computed value (which may be `null`).
     *
     * @see requiredEventTypesCache
     */
    @Volatile
    var isRequiredEventTypesComputed: Boolean = false

    lateinit var metadata: Metadata

    internal var registry = SparseArray<Any>()

    @Volatile
    private var stateListener: TaskStateListener? = null

    @Volatile
    private var currentRuntime: TaskRuntime? = null

    @Volatile
    var pauseFor: Long = -1

    @Volatile
    var pauseStartTime: Long = -1

    private var previousLaunchTime = -1L

    private var onPausedListener: OnTaskPausedStateChangedListener? = null

    private val isPaused: Boolean
        get() {
            if (pauseFor == -1L || pauseStartTime == -1L) {
                return false
            }
            if (System.currentTimeMillis() - pauseStartTime > pauseFor) {
                pauseFor = -1
                pauseStartTime = -1
                onPausedListener?.onTaskPauseStateChanged(checksum)
                return false
            }
            return true
        }

    fun pause(@IntRange(from = 1) duration: Long) {
        synchronized(this) {
            check(duration > 0) {
                "The pause duration must be positive!"
            }
            check(!isPaused) {
                "The task is already paused!"
            }
            pauseFor = duration
            pauseStartTime = System.currentTimeMillis()
            residentLaunchLease.invalidate()
            onPausedListener?.onTaskPauseStateChanged(checksum)
        }
    }

    fun requireFlow(): RootFlow = requireNotNull(flow) {
        "RootFlow is not initialized!"
    }

    fun setStateListener(listener: TaskStateListener?) {
        stateListener = listener
    }

    fun setOnPausedStateChangedListener(listener: OnTaskPausedStateChangedListener?) {
        onPausedListener = listener
    }

    /**
     * Halt the runtime if running.
     *
     * @param reset Reset the task cache.
     */
    fun halt(reset: Boolean) {
        synchronized(this) {
            residentLaunchLease.invalidate()
            currentRuntime?.halt()
            if (reset) {
                resetCache()
            }
        }
    }

    private fun resetCache() {
        foregroundEntryState.reset()
        pauseFor = -1L
        pauseStartTime = -1L
        onPausedListener?.onTaskPauseStateChanged(checksum)
        previousArgumentHash = -1
        previousLaunchTime = -1L
    }

    private inner class SnapshotObserver(private val snapshot: TaskSnapshot) :
        TaskRuntime.Observer {

        private var snapshotAdded: Boolean? = null

        /**
         * The failure reason of every applet that terminated unsuccessfully during this run,
         * keyed by the applet instance (identity, not `equals`).
         *
         * **Deliberately NOT a latch.** The old code kept a single "first failure" string and
         * pasted it onto whatever failed later, so a run that first missed a condition — whose
         * `actual` is the text it was matching, e.g. a Douyin toast — and later died on an action
         * reported that unrelated text as the action's reason. Each applet keeps its own reason
         * now, and the summary line asks for the reason of the applet it names.
         *
         * The stored value is already flattened/truncated by [formatFailureReason], or
         * [FAILURE_REASON_NONE] when that applet failed without reporting a cause. It is captured
         * in the callback because the pooled [AppletResult] — and therefore `runtime.result` — is
         * recycled the moment this callback returns.
         */
        private val failureReasons = IdentityHashMap<Applet, String>()

        /**
         * The reason captured for [applet] when it terminated unsuccessfully, or `null` when that
         * applet did not fail in this run (or was never reported to the observer at all — a
         * repetitive flow does not report its failing children).
         */
        internal fun reasonOf(applet: Applet): String? = failureReasons[applet]

        override fun onAppletStarted(victim: Applet, runtime: TaskRuntime) {
            if (victim is Flow) {
                debugLogcat(indent(runtime.tracker.depth) + victim.relationToString() + victim)
            }
            snapshot.current = runtime.tracker.getCurrentHierarchy()
        }

        override fun onAppletTerminated(victim: Applet, runtime: TaskRuntime) {
            val indents = indent(runtime.tracker.depth)
            debugLogcat(indents + victim.relationToString() + "$victim -> ${runtime.isSuccessful}")
            // Persist a successful *action*: the user's question after a delay is "did the click
            // actually happen?", and the fine-grained trace buffer that would have answered it is
            // cleared on the success path. One line per action only — conditions run far more
            // often and would drown the file. Mirrors the failure line's shape below, and is
            // admitted to trace.log through TraceFileLog.PERSIST_KEYS ("XTask: action done").
            if (runtime.isSuccessful && victim.isAction) {
                logcat("XTask: action done ${victim::class.java.simpleName} title=${metadata.title}")
            }
            if (!runtime.isSuccessful) {
                // Capture *why*, right here: Flow recycles the pooled AppletResult immediately
                // after this callback, so `runtime.result.actual` / `.throwable` are gone by the
                // time launch() writes its summary line.
                //
                // The reason is kept PER APPLET, not as a single "first failure" latch: a run
                // that first missed a condition (whose `actual` is the text it was matching, e.g.
                // a Douyin toast) and later died on an action must report the *action's* own
                // reason. A latch pasted the earlier, unrelated text onto the later failure.
                //
                // Nothing is persisted here — the capture stays debug-only so a failed run still
                // costs exactly ONE persisted line (launch() writes it), and a resident task
                // whose event gate misses on every content change must not double its output.
                val reason = formatFailureReason(
                    runtime.result.actual, runtime.result.throwable
                ) ?: FAILURE_REASON_NONE
                failureReasons[victim] = reason
                // Keep the debug-only detail for local debugging; it is not persisted.
                debugLogcat(
                    indents + "reason: $reason (" +
                            "${victim::class.java.simpleName})"
                )
            }
            snapshot.current = -1
            if (isResident && snapshotAdded == null && victim is When) {
                if (runtime.isSuccessful) {
                    snapshotAdded = true
                    // As for resident task, only when the event is hit, we offer the snapshot
                    snapshots.offerFirst(snapshot)
                    runtime.snapshot = snapshot
                } else {
                    snapshotAdded = false
                }
            } else if (isOneshot && snapshotAdded != true) {
                snapshotAdded = true
                snapshots.offerFirst(snapshot)
                runtime.snapshot = snapshot
            }
            if (snapshotAdded != false) {
                val hierarchy = runtime.tracker.getCurrentHierarchy()
                if (runtime.isSuccessful) {
                    snapshot.successes.add(hierarchy)
                } else {
                    snapshot.failures.add(
                        TaskSnapshot.Failure.fromAppletResult(hierarchy, runtime.result)
                    )
                }
            }
        }

        override fun onAppletSkipped(victim: Applet, runtime: TaskRuntime) {
            debugLogcat(indent(runtime.tracker.depth) + victim.relationToString() + "$victim -> skipped")
        }

        private fun indent(count: Int): String {
            return Collections.nCopies(count, '-').joinToString("")
        }

        private fun Applet.relationToString(): String {
            if (index == 0) return ""
            return if (isAnd) "And " else if (isOr) "Or " else "Anyway "
        }

    }

    /**
     * Launch the task.
     *
     * @return `true` if the task starts executed and `false` otherwise
     */
    suspend fun launch(
        runtime: TaskRuntime,
        residentToken: ResidentLaunchLease.Token? = null,
        residentListener: TaskStateListener? = null,
        residentArgumentHash: Int? = null
    ) {
        var snapshot: TaskSnapshot? = null
        var launchListener: TaskStateListener? = null
        var published = false
        try {
            // Token validation and currentRuntime publication share the halt/pause lock.
            // No listener, launch timestamp, or snapshot is touched for a rejected worker.
            val accepted = synchronized(this) {
                if (!runtime.isActive || isPaused
                    || (residentToken != null && !canLaunchResident(residentToken))
                ) false else {
                    snapshot = TaskSnapshot(UUID.randomUUID().toString(), checksum, System.currentTimeMillis())
                    launchListener = if (residentToken == null) stateListener else residentListener
                    if (residentToken != null && residentArgumentHash != null) {
                        previousArgumentHash = residentArgumentHash
                    }
                    previousLaunchTime = SystemClock.uptimeMillis()
                    stateListener = launchListener
                    currentRuntime = runtime
                    published = true
                    // Only the startup window is single-flight. Suspending runtimes retain
                    // their original re-entry behavior once this runtime is visible.
                    residentToken?.let { residentLaunchLease.release(it) }
                    true
                }
            }
            if (!accepted) {
                debugLogcat("Current task(${metadata.title}) is paused or its launch is obsolete!")
                return
            }
            runtime.observer = SnapshotObserver(requireNotNull(snapshot))
            launchListener?.onTaskStarted(runtime)
            runtime.clearTrace()
            prepareRuntime(runtime)
            runtime.isSuccessful = requireFlow().apply(runtime).isSuccessful
            if (runtime.isSuccessful) {
                // Drop the fine-grained per-applet log on success to avoid
                // flooding trace.log; only the Started/Success lines remain.
                runtime.clearTrace()
                launchListener?.onTaskSuccess(runtime)
            } else {
                // A failure right at an event gate means the event didn't
                // match (the task simply didn't trigger), which is not a real
                // error — suppress the detailed per-applet log to avoid
                // flooding trace.log when常驻 tasks are triggered by frequent
                // events. Emit it only for genuine execution failures.
                val stalledOnEventGate = runCatching { runtime.currentApplet.isEventGate }
                    .getOrDefault(false)
                if (stalledOnEventGate) runtime.clearTrace() else runtime.flushTrace()
                // One line that survives the trace purge above: which applet actually failed and
                // what its verdict was. Without it a "stuck on the event gate" run is silent and
                // the failure cannot be diagnosed from an exported log at all.
                //
                // `reason` is the whole point: without it the exported log said *where* a run
                // died but never *why* (`svc: not found`, `stderr text`, ...), which left the user
                // with nothing actionable. It is flattened/truncated by formatFailureReason and
                // absent only when the applet reported neither a value nor an exception.
                val observer = runtime.observer as? SnapshotObserver
                // The reason must belong to the applet this line names. The observer captured
                // each failing applet's own reason while its result was still alive; asking it
                // for THIS applet's reason is what keeps an earlier, unrelated failure (a
                // condition that missed, whose `actual` is the text it matched) off this line.
                // The fallback covers a repetitive flow, which Flow never reports to the
                // observer. Never let the *reason* itself throw: this line is the last evidence
                // of a failed run, and `runtime.result` is a non-null assertion.
                val failedApplet = runCatching { runtime.currentApplet }.getOrNull()
                val reason = failedApplet?.let { observer?.reasonOf(it) }
                    ?: runCatching {
                        formatFailureReason(runtime.result.actual, runtime.result.throwable)
                    }.getOrNull()
                    ?: FAILURE_REASON_NONE
                logcat(
                    "XTask: failure at ${runtime.currentApplet::class.java.simpleName} " +
                            "eventGate=$stalledOnEventGate " +
                            "events=${runtime.events?.map { it.type }} " +
                            "title=${metadata.title} " +
                            "reason=$reason"
                )
                launchListener?.onTaskFailure(runtime)
            }
        } catch (t: Throwable) {
            runtime.isSuccessful = false
            when (t) {
                is CancellationException -> {
                    launchListener?.onTaskCancelled(runtime)
                    if (isResident) snapshot?.let { snapshots.remove(it) }
                }

                is TaskRuntime.StopshipException -> {
                    launchListener?.onTaskCancelled(runtime)
                }

                else -> {
                    runtime.flushTrace()
                    launchListener?.onTaskError(runtime, t)
                }
            }
            // A throwable that escaped the run (rather than an applet returning a failure) also
            // needs a persisted one-liner: `logcatStackTrace` below is logcat-only, so a release
            // build would keep no evidence of it at all. Cancellation and a deliberate stop are
            // not failures and stay untouched.
            if (t !is CancellationException && t !is TaskRuntime.StopshipException) {
                val at = runCatching { runtime.currentApplet::class.java.simpleName }
                    .getOrDefault("unknown")
                logcat(
                    "XTask: failure at $at " +
                            "title=${metadata.title} " +
                            "reason=${formatFailureReason(null, t) ?: FAILURE_REASON_NONE}"
                )
            }
            t.logcatStackTrace()
        } finally {
            snapshot?.let { finished ->
                finished.endTimestamp = System.currentTimeMillis()
                finished.isSuccessful = runtime.isSuccessful
                finished.closeLog()
                snapshots.removeIf { it.contentEquals(finished) }
                if (snapshots.size > MAX_SNAPSHOT_COUNT) snapshots.pollLast()
            }
            synchronized(this) {
                // A suspended/old generation can finish after a newer launch has started.
                if (published && currentRuntime === runtime) {
                    currentRuntime = null
                    if (stateListener === launchListener) stateListener = null
                    clearValues()
                }
            }
            residentToken?.let { residentLaunchLease.release(it) }
            runtime.recycle()
        }
    }

    fun getRuntime(): TaskRuntime? {
        return currentRuntime
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as XTask

        if (checksum != other.checksum) return false

        return true
    }

    override fun hashCode(): Int {
        return checksum.hashCode()
    }

    /**
     * Whether this launch would be a duplicate of the previous one, i.e. the very same event
     * arriving again within the throttle window.
     *
     * A window only makes sense for events that repeat by themselves. Entering a package (or
     * a notification, a screen-on, a tick) happens once per occurrence, so throttling those
     * only loses real triggers — that is exactly what made "enter the camera app" fail
     * intermittently. Content changes are the ones that genuinely storm.
     *
     * @param argumentHash hash of the event batch that triggered this launch.
     * @param eventType the event type that fired, or `null` when unknown (kept for
     *        compatibility: unknown collapses to the old, most conservative behaviour).
     * @return `true` if the launch should be skipped as an overheat.
     */
    fun isOverheat(argumentHash: Int, eventType: Int? = null): Boolean {
        if (argumentHash != previousArgumentHash) return false
        if (previousLaunchTime == -1L) return false
        val limit = when (eventType) {
            Event.EVENT_ON_CONTENT_CHANGED -> RATE_LIMIT_CONTENT_CHANGED
            null -> RATE_LIMIT
            // All other events are one-shot in practice: entering an app, receiving a
            // notification, a tick, a screen state change... Never drop them.
            else -> return false
        }
        return SystemClock.uptimeMillis() - previousLaunchTime <= limit
    }

    fun interface OnTaskPausedStateChangedListener {
        fun onTaskPauseStateChanged(checksum: Long)
    }

    fun clone(factory: AppletFactory): XTask {
        return toDTO().toXTask(factory, false)
    }

    interface TaskStateListener {

        fun onTaskStarted(runtime: TaskRuntime) {}

        /**
         * When the task completes due to an unexpected error.
         *
         * **Note**: It's the caller's duty to recycle the [runtime].
         */
        fun onTaskError(runtime: TaskRuntime, t: Throwable) {
            onTaskFinished(runtime)
        }

        /**
         * When the flow completes failed.
         *
         * **Note**: It's the caller's duty to recycle the [runtime].
         */
        fun onTaskFailure(runtime: TaskRuntime) {
            onTaskFinished(runtime)
        }

        /**
         * When the task completes successful.
         *
         * **Note**: It's the caller's duty to recycle the [runtime].
         */
        fun onTaskSuccess(runtime: TaskRuntime) {
            onTaskFinished(runtime)
        }

        /**
         * When the task is cancelled.
         */
        fun onTaskCancelled(runtime: TaskRuntime) {
            onTaskFinished(runtime)
        }

        /**
         * When the task is finished, for no matter what.
         */
        fun onTaskFinished(runtime: TaskRuntime) {}
    }

    @Serializable
    data class Metadata(
        @SerialName("ti") var title: String,

        @SerialName("ty") var taskType: Int = TYPE_RESIDENT,

        @SerialName("d") var description: String? = null,

        @SerialName("c") var creationTimestamp: Long = -1,

        @SerialName("m") var modificationTimestamp: Long = -1,

        @SerialName("s") var checksum: Long = -1,

        @SerialName("a") var author: String? = null,

        @SerialName("p") var isPreload: Boolean = false,

        /**
         * Do not set the default version to BuildConfig.VERSION_CODE, because old version
         * task may not have this field. Setting to zero helps us to tell whether it is a
         * legacy task.
         */
        @SerialName("v") var version: Int = 0,
    ) : Parcelable {

        inline val identifier get() = checksum.toString().md5.substring(0, 7)

        val spannedDescription get() = description?.replace("\n", "<br>")?.parseAsHtml()

        constructor(parcel: Parcel) : this(
            parcel.readString()!!,
            parcel.readInt(),
            parcel.readString(),
            parcel.readLong(),
            parcel.readLong(),
            parcel.readLong(),
            parcel.readString(),
            parcel.readByte() != 0.toByte(),
            parcel.readInt()
        )

        override fun writeToParcel(parcel: Parcel, flags: Int) {
            parcel.writeString(title)
            parcel.writeInt(taskType)
            parcel.writeString(description)
            parcel.writeLong(creationTimestamp)
            parcel.writeLong(modificationTimestamp)
            parcel.writeLong(checksum)
            parcel.writeString(author)
            parcel.writeByte(if (isPreload) 1 else 0)
            parcel.writeInt(version)
        }

        override fun describeContents(): Int {
            return 0
        }

        companion object CREATOR : Parcelable.Creator<Metadata> {
            override fun createFromParcel(parcel: Parcel): Metadata {
                return Metadata(parcel)
            }

            override fun newArray(size: Int): Array<Metadata?> {
                return arrayOfNulls(size)
            }
        }

    }
}