/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.runtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/** A task's entry memory. The query and its commit are serialized, not just the write. */
class ForegroundEntryState {

    data class Foreground(
        val packageName: String,
        val activityName: String? = null,
        val paneTitle: String? = null
    )

    /**
     * One enter/exit candidate for this task's entry memory.
     *
     * [timestamp] is the producing event's time in [android.os.SystemClock.uptimeMillis] base,
     * `0` meaning *unknown* — the same contract as [Event.timestamp]. It only exists so a
     * signal can be proven older than a strict-live observation; an unknown time is never
     * treated as stale, so every producer that does not stamp its events keeps working.
     */
    data class Signal(
        val entered: Boolean, val foreground: Foreground, val timestamp: Long = 0L
    )

    data class Snapshot(
        val livePackage: String?,
        val foreground: Foreground?,
        val entry: Foreground?,
        val previousPackage: String?
    ) {
        companion object {
            val EMPTY = Snapshot(null, null, null, null)
        }
    }

    private class Generation {
        val mutex = Mutex()
        var lastPackage: String? = null
        var lastSignalBatch: Any? = null

        /**
         * Causal barrier: the time of the most recent *proven* strict-live observation, or `0`
         * when no such observation exists yet. It is monotonic inside one generation and a
         * [reset] starts a fresh generation, so re-arming never inherits an old barrier.
         */
        var liveObservedAt: Long = 0L
    }

    private val generation = AtomicReference(Generation())

    /** Re-arm without waiting for an old worker's foreground/Binder query. */
    fun reset() {
        generation.set(Generation())
    }

    suspend fun observe(
        signals: List<Signal>, isCurrentBatch: () -> Boolean = { true },
        batchToken: Any? = null,
        /**
         * Time of the strict-live sample [query] returns, in the `SystemClock.uptimeMillis`
         * base, read lazily *after* [query] completed. The engine has no clock of its own and
         * must not gain an Android dependency, so the caller supplies it; `<= 0` means unknown
         * and never advances the barrier.
         */
        observedAt: () -> Long = { 0L },
        query: suspend () -> Foreground?
    ): Snapshot {
        val current = generation.get()
        return current.mutex.withLock {
            if (current !== generation.get() || !isCurrentBatch()) return@withLock Snapshot.EMPTY
            val live = query()?.takeIf { it.packageName.isNotEmpty() }
            currentCoroutineContext().ensureActive()
            // A disabled task's late query must not consume the newly enabled task's entry.
            if (current !== generation.get() || !isCurrentBatch()) return@withLock Snapshot.EMPTY
            val previous = current.lastPackage
            // Racing launches may carry the same event array. Consume its real signals only
            // once, but still read live foreground; a distinct batch can report another entry.
            val entrySignals = if (batchToken != null && current.lastSignalBatch === batchToken) {
                emptyList()
            } else signals
            // Causal barrier: only a *proven* live sample advances it, and it never rewinds.
            val sampledAt = if (live != null) observedAt() else 0L
            if (sampledAt > 0L && sampledAt > current.liveObservedAt) {
                current.liveObservedAt = sampledAt
            }
            // Without live, an enter/exit can only be believed if it is not provably older than
            // the newest live sample. Unknown (<= 0) and same-millisecond signals are kept: a
            // tie cannot be ordered, so dropping it could erase a real departure.
            val causalSignals = if (live == null) {
                val barrier = current.liveObservedAt
                entrySignals.filterNot {
                    it.timestamp > 0L && barrier > 0L && it.timestamp < barrier
                }
            } else entrySignals
            val entered = causalSignals.lastOrNull {
                it.entered && it.foreground.packageName.isNotEmpty()
            }?.foreground
            val foreground: Foreground?
            val entry: Foreground?
            if (live != null) {
                foreground = live
                // Foreign/stale event packages cannot manufacture a departure from live.
                val explicitReentry = entered?.packageName == live.packageName && entrySignals.any {
                    !it.entered && it.foreground.packageName == live.packageName
                }
                entry = live.takeIf { it.packageName != previous || explicitReentry }
                current.lastPackage = live.packageName
            } else {
                // Only genuine exit/enter signals can change memory when live is unavailable.
                // Exits precede enters logically; the dispatcher emits [enter, exit, window].
                if (causalSignals.any { !it.entered && it.foreground.packageName == previous }) {
                    current.lastPackage = null
                }
                foreground = entered
                entry = entered?.takeIf { it.packageName != current.lastPackage }
                if (entered != null) current.lastPackage = entered.packageName
            }
            if (entrySignals.isNotEmpty() && batchToken != null) current.lastSignalBatch = batchToken
            Snapshot(live?.packageName, foreground, entry, previous)
        }
    }
}

/** One immutable observation for all entry gates in a runtime/event batch, including OR peers. */
class ForegroundEntryMemo {

    private class Generation {
        val mutex = Mutex()
        var snapshot: ForegroundEntryState.Snapshot? = null
    }

    private val generation = AtomicReference(Generation())

    fun reset() {
        generation.set(Generation())
    }

    suspend fun observe(
        observer: suspend (isCurrentBatch: () -> Boolean) -> ForegroundEntryState.Snapshot
    ): ForegroundEntryState.Snapshot {
        val current = generation.get()
        return current.mutex.withLock {
            if (current !== generation.get()) return@withLock ForegroundEntryState.Snapshot.EMPTY
            current.snapshot ?: observer { current === generation.get() }.let { snapshot ->
                if (current !== generation.get()) {
                    ForegroundEntryState.Snapshot.EMPTY
                } else {
                    current.snapshot = snapshot
                    snapshot
                }
            }
        }
    }
}
