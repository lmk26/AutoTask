/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.task

/** A per-task reservation for enqueue -> active-runtime publication, not a cooldown. */
class ResidentLaunchLease {
    class Token internal constructor(internal val generation: Any) {
        internal var cancel: (() -> Unit)? = null
        internal val pending = ArrayList<() -> Unit>()
        internal var finished = false
    }

    private var generation = Any()
    private var current: Token? = null

    @Synchronized
    fun reserve(retryOnPending: ((Token) -> Unit)? = null): Token? {
        current?.let { token ->
            // One backlog slot per task, not one per event. A burst of wake-ups while a run is in
            // flight is, from the task's point of view, ONE backlog: they all describe the same
            // moment, so replaying every one of them would run the rule once per queued event
            // (a burst of 21 screen updates became 12 launches before this change). Keeping only
            // the newest means "after this run finishes, look at the screen once more".
            // The newest one wins because a later batch is a later observation of the same burst.
            retryOnPending?.let { retry ->
                token.pending.clear()
                token.pending.add { retry(token) }
            }
            return null
        }
        return Token(generation).also { current = it }
    }

    @Synchronized
    fun isCurrent(token: Token): Boolean = current === token && token.generation === generation

    @Synchronized
    fun isCurrentGeneration(token: Token): Boolean = token.generation === generation

    /** Binding before a lazy worker starts also covers cancellation before its body runs. */
    fun bind(token: Token, cancel: () -> Unit) {
        val obsolete = synchronized(this) {
            if (isCurrent(token)) {
                token.cancel = cancel
                false
            } else true
        }
        if (obsolete) cancel()
    }

    @Synchronized
    fun release(token: Token) {
        if (isCurrent(token)) {
            current = null
            token.cancel = null
        }
    }

    /** Drain only after worker completion, never while a newly published runtime is starting. */
    @Synchronized
    fun finish(token: Token): List<() -> Unit> {
        if (token.finished) return emptyList()
        token.finished = true
        release(token)
        val pending = if (token.generation === generation) token.pending.toList() else emptyList()
        token.pending.clear()
        return pending
    }

    /** Never wait for a slow worker/Binder call, and never cancel a later generation. */
    fun invalidate() {
        val cancel = synchronized(this) {
            generation = Any()
            val old = current
            current = null
            old?.pending?.clear()
            old?.cancel.also { old?.cancel = null }
        }
        cancel?.invoke()
    }
}
