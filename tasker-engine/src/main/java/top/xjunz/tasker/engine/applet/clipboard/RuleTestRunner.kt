/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import kotlinx.coroutines.CoroutineScope
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Anyway
import top.xjunz.tasker.engine.applet.base.Do
import top.xjunz.tasker.engine.applet.base.Else
import top.xjunz.tasker.engine.applet.base.ElseIf
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.RootFlow
import top.xjunz.tasker.engine.applet.factory.AppletFactory
import top.xjunz.tasker.engine.applet.util.clone
import top.xjunz.tasker.engine.applet.util.isDescendantOf
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskRuntime.Companion.obtainTaskRuntime
import top.xjunz.tasker.engine.task.XTask
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Really executes the rules selected in the editor, backing the *测试规则* action when
 * [RuleTestMode.EXECUTE] (the default) is configured.
 *
 * ## Why a synthetic task instead of the user's task
 *
 * "Test these rules" must never run the whole task: the neighbouring rules belong to the user's
 * automation and would fire unrelated real actions. So the selection is *deep cloned* into a fresh
 * [RootFlow] holding nothing but
 * 1. an optional preamble (the task's own `PreloadFlow`, so global referents such as "current top
 *    app" resolve exactly like in a real run), and
 * 2. one clone per selected rule.
 *
 * That [Plan] is then handed to the *existing* execution machinery — a throwaway [XTask] driven by
 * `XTask.launch(obtainTaskRuntime(task))`, the same call `OneshotTaskScheduler` makes — so no new
 * execution engine exists. `XTask.launch` recycles its [TaskRuntime] in its own `finally`; this
 * object therefore recycles the runtime only when the launch is never reached.
 *
 * ## What the caller must guarantee
 *
 * - The clones are taken from the live editor tree, so **unsaved edits are exactly what runs**.
 *   The UI states that before running.
 * - A real run needs explicit confirmation; see `AppletOperationMenuHelper`.
 * - [run] blocks until the flow finishes and must not be called on the main thread.
 *
 * This object has no Android dependency; it is exercised by the JVM production suite.
 *
 * @author chenyubo10665 2026/11/21
 */
object RuleTestRunner {

    /** Title of the throwaway task; it is never persisted, only used for logs/snapshots. */
    const val TEST_TASK_TITLE = "rule-test"

    /** Low bits of `AppletIndexer`'s track that address a direct child of the root flow. */
    private const val ROOT_INDEX_MASK = (1L shl Applet.FLOW_CHILD_COUNT_BITS) - 1L

    /** Per-rule execution outcome. */
    enum class Status {
        /** The rule ran and reported success. */
        SUCCESS,

        /** The rule ran and failed (its criterion failed, or its action threw). */
        FAILURE,

        /** The engine never reached the rule (relation/short-circuit/interruption). */
        SKIPPED,
    }

    /** One selected rule as it appears in the synthetic test flow. */
    class Entry(
        /** The original rule inside the editor; never mutated by a test run. */
        val source: Applet,
        /** Its deep clone, which is what actually executes. */
        val clone: Applet,
        /** Index of [clone] in the synthetic root flow; used to read the snapshot. */
        val rootIndex: Int,
    )

    /** A fully composed, side-effect-free description of what a run would execute. */
    class Plan(
        /** The synthetic root flow to execute. A fresh tree; nothing here is the user's object. */
        val flow: RootFlow,
        /** Cloned selected rules, in execution order. */
        val entries: List<Entry>,
    )

    /** Why a run could not be composed. UI maps these to readable strings. */
    enum class Reason {
        /** Nothing selected. */
        EMPTY_SELECTION,

        /** The selection contains the task's root flow, which is not a rule. */
        SELECTION_IS_ROOT,

        /** A selected rule is detached, so there is no well-formed subtree to copy. */
        DETACHED,
    }

    sealed class ComposeResult {
        class Ready(val plan: Plan) : ComposeResult()
        class Failure(val reason: Reason) : ComposeResult()
    }

    /** One rule's outcome after a run. */
    class EntryOutcome(
        val source: Applet,
        val status: Status,
        /** Failure detail (exception or actual value) when [status] is FAILURE. */
        val detail: String? = null,
    )

    /** The result of one real test run. */
    class Outcome(
        val isSuccessful: Boolean,
        val outcomes: List<EntryOutcome>,
        /** A throwable that escaped the flow itself (not a per-rule failure). */
        val error: Throwable? = null,
    )

    /**
     * Seeds `runtime.ifSuccessful` before a selected *body* flow, so the body actually runs.
     *
     * `Do`/`Then`/`Anyway`/`Else`/`ElseIf` gate themselves on the result of their preceding `If`.
     * When the user selects only the body (the usual case — that is where the actions live), that
     * `If` is not part of the selection, so without a seed the body would be reported as SKIPPED
     * and the *测试规则* action would appear to do nothing.
     */
    private class ConditionSeed(private val value: Boolean) : Applet() {
        init {
            relation = REL_ANYWAY
            argumentTypes = IntArray(0)
        }

        override suspend fun apply(runtime: TaskRuntime): AppletResult {
            runtime.ifSuccessful = value
            return AppletResult.EMPTY_SUCCESS
        }
    }

    /** The value a body flow needs from its (unselected) preceding condition. */
    private fun seedFor(applet: Applet): Boolean? = when (applet) {
        is Else, is ElseIf -> false
        // Anyway and Do both require a decided condition (null means "no If was ever hit").
        is Do, is Anyway -> true
        else -> null
    }

    /**
     * Build the synthetic flow for [selection].
     *
     * [preamble] holds rules that must run before the selection for referents to resolve — in the
     * app that is the task's `PreloadFlow`; it is cloned as well, so the user's instance is never
     * executed or mutated.
     *
     * The relation *between* selected entries is forced to "anyway": they are independent probes
     * the user hand-picked, so an AND/OR against a neighbour outside the selection must not
     * silently skip the second one. Each clone's own subtree keeps its original semantics.
     *
     * Nested selections are collapsed to their outermost rule: executing both would run the inner
     * actions twice.
     */
    fun compose(
        selection: List<Applet>,
        factory: AppletFactory,
        preamble: List<Applet> = emptyList(),
    ): ComposeResult {
        if (selection.isEmpty()) return ComposeResult.Failure(Reason.EMPTY_SELECTION)
        val picked = ArrayList<Applet>(selection.size)
        selection.forEach { candidate ->
            if (picked.any { it === candidate }) return@forEach
            if (candidate is RootFlow) return ComposeResult.Failure(Reason.SELECTION_IS_ROOT)
            if (candidate.parent == null) return ComposeResult.Failure(Reason.DETACHED)
            picked.add(candidate)
        }
        val roots = picked.filter { candidate ->
            picked.none { other ->
                other !== candidate && other is Flow && candidate.isDescendantOf(other)
            }
        }
        if (roots.isEmpty()) return ComposeResult.Failure(Reason.EMPTY_SELECTION)

        val flow = RootFlow()
        val entries = ArrayList<Entry>(roots.size)
        preamble.forEach { source ->
            val cloned = source.clone(factory, false)
            cloned.parent = flow
            cloned.index = flow.size
            flow.add(cloned)
        }
        roots.forEach { source ->
            val cloned = source.clone(factory, false)
            // Independent probes: never let a neighbour's result skip this one.
            cloned.relation = Applet.REL_ANYWAY
            // A selected body flow needs its (unselected) condition result; otherwise it would be
            // skipped and the user would see "nothing happened" for the rules they picked.
            seedFor(cloned)?.let { seed ->
                val seedApplet = ConditionSeed(seed)
                seedApplet.parent = flow
                seedApplet.index = flow.size
                flow.add(seedApplet)
            }
            cloned.parent = flow
            cloned.index = flow.size
            flow.add(cloned)
            entries.add(Entry(source, cloned, cloned.index))
        }
        return ComposeResult.Ready(Plan(flow, entries))
    }

    /**
     * Execute [plan] through the existing one-shot machinery and map the snapshot back to the
     * selected rules.
     *
     * Single-flight is enforced **here**, not in the UI: [RuleTestGate] is claimed before anything
     * runs and released in `finally`, so two panels (or a double tap) can never fire two batches of
     * real actions concurrently.
     *
     * @return `null` when another run already holds the gate (nothing was executed).
     */
    suspend fun run(scope: CoroutineScope, plan: Plan): Outcome? {
        if (!RuleTestGate.tryEnter()) return null
        try {
            return execute(scope, plan)
        } finally {
            RuleTestGate.exit()
        }
    }

    private suspend fun execute(scope: CoroutineScope, plan: Plan): Outcome {
        val task = XTask()
        task.metadata = XTask.Metadata(TEST_TASK_TITLE, XTask.TYPE_ONESHOT)
        task.flow = plan.flow

        var escaped: Throwable? = null
        var finished: Boolean? = null
        task.setStateListener(object : XTask.TaskStateListener {
            override fun onTaskSuccess(runtime: TaskRuntime) {
                finished = true
            }

            override fun onTaskFailure(runtime: TaskRuntime) {
                finished = false
            }

            override fun onTaskCancelled(runtime: TaskRuntime) {
                finished = false
            }

            override fun onTaskError(runtime: TaskRuntime, t: Throwable) {
                escaped = t
                finished = false
            }
        })

        val runtime = scope.obtainTaskRuntime(task)
        var handedToTask = false
        try {
            handedToTask = true
            task.launch(runtime)
        } finally {
            // XTask.launch recycles in its own finally; only a launch that never ran needs this.
            if (!handedToTask) runtime.recycle()
        }

        val snapshot = task.snapshots.firstOrNull()
        val successes = snapshot?.successes ?: emptySet()
        val failures = snapshot?.failures.orEmpty()
        val outcomes = plan.entries.map { entry ->
            val track = (entry.rootIndex + 1).toLong()
            val matching = failures.filter { (it.hierarchy and ROOT_INDEX_MASK) == track }
            // Prefer a record that carries detail: the ancestor flow of a failed nested rule
            // records a detail-free failure of its own.
            val failure = matching.firstOrNull { it.exception != null || it.actual != null }
                ?: matching.firstOrNull()
            when {
                failure != null -> EntryOutcome(
                    entry.source, Status.FAILURE, failure.exception ?: failure.actual
                )

                successes.any { (it and ROOT_INDEX_MASK) == track } ->
                    EntryOutcome(entry.source, Status.SUCCESS)

                else -> EntryOutcome(entry.source, Status.SKIPPED)
            }
        }
        val isSuccessful = finished ?: outcomes.all { it.status == Status.SUCCESS }
        return Outcome(isSuccessful, outcomes, escaped)
    }

    /**
     * Single dispatcher used by the editor so the mode branch is covered by the JVM suite:
     * [RuleTestMode.STATIC] only inspects and is guaranteed to execute nothing, while
     * [RuleTestMode.EXECUTE] really runs the selection.
     */
    suspend fun dispatch(
        mode: RuleTestMode,
        scope: CoroutineScope,
        selection: List<Applet>,
        root: Flow,
        factory: AppletFactory,
        preamble: List<Applet> = emptyList(),
    ): Dispatch = when (mode) {
        RuleTestMode.STATIC -> Dispatch.Static(AppletRuleInspector.inspect(selection, root))
        RuleTestMode.EXECUTE -> when (val composed = compose(selection, factory, preamble)) {
            is ComposeResult.Failure -> Dispatch.Rejected(composed.reason)
            is ComposeResult.Ready -> {
                val outcome = run(scope, composed.plan)
                if (outcome == null) Dispatch.Busy else Dispatch.Executed(outcome, composed.plan)
            }
        }
    }

    sealed class Dispatch {
        /** Static check only: guaranteed to have executed nothing. */
        class Static(val report: AppletRuleInspector.Report) : Dispatch()

        /** The selection really ran. */
        class Executed(val outcome: Outcome, val plan: Plan) : Dispatch()

        /** The selection could not be turned into a runnable flow; nothing executed. */
        class Rejected(val reason: Reason) : Dispatch()

        /** Another test run is in flight; nothing was executed. */
        object Busy : Dispatch()
    }
}

/**
 * App-wide single-flight gate for real rule runs.
 *
 * A device has one screen, so two concurrent runs are never meaningful — the second batch would
 * fight the first one for focus and clicks. A *global* gate (not a per-editor one) is therefore the
 * correct scope: nested editors and two open batch panels all share it.
 */
object RuleTestGate {

    private val busy = AtomicBoolean(false)

    /** @return `true` when the caller now owns the gate and must [exit] it. */
    fun tryEnter(): Boolean = busy.compareAndSet(false, true)

    fun exit() {
        busy.set(false)
    }

    val isRunning: Boolean get() = busy.get()
}
