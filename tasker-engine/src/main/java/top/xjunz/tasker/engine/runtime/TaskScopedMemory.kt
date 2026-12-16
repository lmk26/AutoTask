/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.runtime

/**
 * Task-scoped scratch memory that survives individual task launches.
 *
 * A [TaskRuntime] is pooled and recycled after every launch, and the values of a
 * [ValueRegistry] are dropped when a launch completes (`XTask.launch` calls `clearValues()` in its
 * `finally`), so neither can remember "what did I already do" across the many launches that a
 * high-frequency trigger (above all `contentChanged`) produces. [XTask.registry] can: it lives on
 * the task object itself and is released together with it. Applets that must remember one launch
 * when the next one starts already use it —
 * [top.xjunz.tasker.engine.applet.base.OncePerPage] is the reference example.
 *
 * That store is `internal` to the engine module, so app-module applets that need the same
 * lifetime cannot touch it directly; this object is the single, documented way in. Nothing is
 * shared between tasks and nothing outlives the [top.xjunz.tasker.engine.task.XTask] instance, so
 * editing a task (which rebuilds the instance) starts from a clean slate.
 *
 * Not thread-safe by itself: like the rest of the task registry it is only touched while a launch
 * of that task is running, and resident launches of one task are single-flight at startup.
 *
 * @author chenyubo10665 2026/11/20
 */
object TaskScopedMemory {

    /**
     * Return the value stored under [key] for the task that [runtime] is attached to, creating it
     * with [initializer] the first time it is asked for.
     *
     * The value is kept as-is, so callers should store a small mutable holder (a map or a
     * one-field box) instead of replacing the slot on every update.
     */
    fun <V : Any> slot(runtime: TaskRuntime, key: Int, initializer: () -> V): V {
        val store = runtime.attachingTask.registry
        @Suppress("UNCHECKED_CAST")
        (store[key] as? V)?.let { return it }
        return initializer().also { store.put(key, it) }
    }

    /**
     * Read the value stored under [key] for [runtime]'s task without creating one.
     *
     * Read-only by design: an applet that merely *runs* must not be able to start tracking state.
     */
    fun <V : Any> peek(runtime: TaskRuntime, key: Int): V? {
        @Suppress("UNCHECKED_CAST")
        return runtime.attachingTask.registry[key] as? V
    }

    /**
     * Drop the value stored under [key], so nothing outlives the work that created it.
     *
     * Pairs with [slot] for state whose lifetime is one launch rather than the task's: release it
     * when that launch ends, and the slot is empty again for the next one.
     */
    fun clear(runtime: TaskRuntime, key: Int) {
        runtime.attachingTask.registry.remove(key)
    }
}
