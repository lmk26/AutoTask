/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.runtime

import android.util.ArrayMap
import androidx.core.util.Pools.SynchronizedPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.utils.illegalArgument
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.If
import top.xjunz.tasker.engine.applet.base.Loop
import top.xjunz.tasker.engine.applet.base.WaitFor
import top.xjunz.tasker.engine.task.TaskSnapshot
import top.xjunz.tasker.engine.task.XTask
import java.util.zip.CRC32

/**
 * The structure storing runtime information of a running [XTask].
 *
 * @author xjunz 2022/08/09
 */
class TaskRuntime private constructor() {

    private object Pool : SynchronizedPool<TaskRuntime>(10)

    private class IndexedReferent(val which: Int, private val referent: Any?) {

        fun getReferentValue(runtime: TaskRuntime): Any? {
            return if (referent is Referent) referent.getReferredValue(which, runtime) else referent
        }
    }

    interface Observer {

        fun onAppletStarted(victim: Applet, runtime: TaskRuntime) {}

        fun onAppletTerminated(victim: Applet, runtime: TaskRuntime) {}

        fun onAppletSkipped(victim: Applet, runtime: TaskRuntime) {}
    }

    internal class StopshipException : RuntimeException()

    companion object {

        const val GLOBAL_SCOPE_TASK = 1
        const val GLOBAL_SCOPE_EVENT = 2

        fun CoroutineScope.obtainTaskRuntime(task: XTask): TaskRuntime {
            val instance = Pool.acquire() ?: TaskRuntime()
            instance._attachingTask = task
            instance.runtimeScope = this
            return instance
        }

        fun CoroutineScope.obtainTaskRuntime(
            task: XTask, registry: ValueRegistry, events: Array<Event>
        ): TaskRuntime {
            val instance = obtainTaskRuntime(task)
            instance.target = events
            instance._events = events
            instance.eventValueRegistry = registry
            return instance
        }

        fun drainPool() {
            while (Pool.acquire() != null) {
                /* no-op */
            }
        }
    }

    var snapshot: TaskSnapshot? = null

    val tracker = AppletIndexer()

    val isActive get() = runtimeScope?.isActive == true

    val result: AppletResult get() = _result!!

    val events: Array<out Event>? get() = _events

    val foregroundEntryMemo = ForegroundEntryMemo()

    private var currentAppGeneration = Any()
    private var currentAppSample: Pair<Any, ForegroundEntryState.Snapshot>? = null

    class CurrentAppObservationBatch internal constructor(
        internal val generation: Any, val events: Array<out Event>?, val task: XTask
    )

    fun captureCurrentAppObservationBatch(): CurrentAppObservationBatch = synchronized(this) {
        CurrentAppObservationBatch(currentAppGeneration, _events, attachingTask)
    }

    fun isCurrentAppObservationBatch(batch: CurrentAppObservationBatch): Boolean = synchronized(this) {
        currentAppGeneration === batch.generation && _events === batch.events
                && _attachingTask === batch.task
    }

    /** Non-suspending view only; acquisition always happens on a suspend launch/apply path. */
    val currentAppObservation: ForegroundEntryState.Snapshot?
        get() = synchronized(this) {
            currentAppSample?.takeIf { it.first === currentAppGeneration }?.second
        }

    fun rememberCurrentAppObservation(
        batch: CurrentAppObservationBatch, snapshot: ForegroundEntryState.Snapshot
    ): Boolean = synchronized(this) {
        if (!isCurrentAppObservationBatch(batch)) false else {
            currentAppSample = batch.generation to snapshot
            true
        }
    }

    /**
     * Identify all arguments applied to the task runtime. This is helpful for judging whether
     * runtimes are identical when hitting the same applet.
     */
    val fingerprint: Long get() = fingerprintCrc.value

    var isSuspending = false

    var observer: Observer? = null

    var currentLoop: Loop? = null

    var shouldStop: Boolean = false

    /**
     * Whether the applying of current applet is successful.
     */
    var isSuccessful = true

    /**
     * Buffers fine-grained per-applet execution logs. Flushed only when the
     * task fails (so a successful run doesn't spam trace.log with one line per
     * applet); cleared on success. See [XTask.launch].
     */
    private val traceBuffer = StringBuilder()

    fun trace(msg: String) {
        traceBuffer.append(msg).append('\n')
    }

    fun flushTrace() {
        if (traceBuffer.isEmpty()) return
        traceBuffer.lineSequence().forEach { line -> if (line.isNotEmpty()) logcat(line) }
        traceBuffer.setLength(0)
    }

    fun clearTrace() {
        traceBuffer.setLength(0)
    }

    /**
     * Whether the applying of current condition [If] successful, can be null if no [If] is ever hit.
     */
    var ifSuccessful: Boolean? = null

    /**
     * The current waiting [WaitFor], whose [WaitFor.remind] will be called when new events arrive.
     *
     * @see onNewEvents
     */
    var waitingFor: WaitFor? = null

    lateinit var currentApplet: Applet

    lateinit var currentFlow: Flow

    private val fingerprintCrc = CRC32()

    private val referents = ArrayMap<String, IndexedReferent>()

    private var _events: Array<Event>? = null

    private var _result: AppletResult? = null

    private var eventValueRegistry: ValueRegistry? = null

    @get:Synchronized
    @set:Synchronized
    private var runtimeScope: CoroutineScope? = null

    /**
     * Target is for applets in a specific flow to use in runtime.
     */
    private var target: Any? = null

    private var _attachingTask: XTask? = null

    val attachingTask: XTask
        get() = requireNotNull(_attachingTask) {
            "Current runtime is not attached!"
        }

    fun shouldSkip(): Boolean {
        return currentLoop?.shouldContinue == true || currentLoop?.shouldBreak == true
    }

    fun updateFingerprint(any: Any?) {
        fingerprintCrc.update(any.hashCode())
    }

    fun ensureActive() {
        runtimeScope?.ensureActive()
    }

    fun halt() {
        runtimeScope?.cancel("The runtime is halt manually!")
    }

    /**
     * Get or put a global variable if absent. The variable is stored as per the [scope]. More specific,
     * within an [ValueRegistry].
     */
    fun <V : Any> getScopedValue(scope: Int, key: Any, initializer: () -> V): V {
        val registry = when (scope) {
            GLOBAL_SCOPE_EVENT -> eventValueRegistry
            GLOBAL_SCOPE_TASK -> attachingTask
            else -> illegalArgument("scope", scope)
        } // fallback to task registry if there is no event value registry
            ?: attachingTask
        return if (key is ValueRegistry.WeakKey) {
            registry.getWeakValue(key, initializer)
        } else {
            registry.getValue(key, initializer)
        }
    }

    fun getReferenceArgument(applet: Applet, which: Int): Any? {
        check(applet.references.containsKey(which)) {
            "Argument $which is not referring to anything!"
        }
        val name = applet.references[which]
        checkNotNull(name) {
            "Argument $which is referring a null referent name!"
        }
        return getReferentByName(name)
    }

    fun registerReferent(referent: Any?) {
        registerReferentFor(currentApplet, referent)
    }

    private fun registerReferentFor(applet: Applet, referent: Any?) {
        applet.referents.forEach { (which, name) ->
            referents[name] = IndexedReferent(which, referent)
        }
    }

    fun registerResult(applet: Applet, result: AppletResult) {
        _result = result
        if (result.isSuccessful && result.returned != null) {
            registerReferentFor(applet, result.returned!!)
        }
    }

    private fun getReferentByName(name: String?): Any? {
        return referents[name]?.getReferentValue(this)
    }

    fun setTarget(any: Any?) {
        target = any
    }

    fun getRawTarget(): Any? {
        return target
    }

    fun <T> getTarget() = requireNotNull(target) { "Target is not set!" }.casted<T>()

    /**
     * Called when new events arrive while this runtime is still active.
     */
    fun onNewEvents(newEvents: Array<Event>) {
        if (waitingFor != null) {
            synchronized(this) {
                currentAppGeneration = Any()
                _events = newEvents
                currentAppSample = null
                foregroundEntryMemo.reset()
            }
            waitingFor?.remind()
        }
    }

    /**
     * A launch-scoped cleanup hook, run exactly once from [recycle] — after the launch has
     * finished, whether it succeeded, failed or was cancelled, and before the runtime returns to
     * the pool.
     *
     * The engine has no opinion about what is cleaned up; the app layer uses it to release the
     * per-launch state it attached to this runtime (e.g. the "previous app" memory of
     * 「返回之前的应用程序」), so nothing outlives the run that created it.
     */
    private var recycleCleanup: (() -> Unit)? = null

    fun registerRecycleCleanup(cleanup: () -> Unit) {
        synchronized(this) { recycleCleanup = cleanup }
    }

    fun recycle() {
        // Invoked outside the lock below: the cleanup may touch other state.
        synchronized(this) { recycleCleanup.also { recycleCleanup = null } }?.invoke()
        synchronized(this) {
            currentAppGeneration = Any()
            currentAppSample = null
            _events = null
            foregroundEntryMemo.reset()
        }
        eventValueRegistry = null
        _result = null
        _attachingTask = null
        runtimeScope = null
        referents.clear()
        tracker.reset()
        isSuspending = false
        observer = null
        target = null
        isSuccessful = true
        ifSuccessful = null
        waitingFor = null
        fingerprintCrc.reset()
        snapshot = null
        currentLoop = null
        shouldStop = false
        Pool.release(this)
    }

    override fun toString(): String {
        return "TaskRuntime@${hashCode().toString(16)}(${attachingTask.title})"
    }
}