/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.When
import top.xjunz.tasker.engine.runtime.TaskRuntime

/**
 * 「当处于指定应用内时」: a *state* gate — while the target package is in the foreground.
 *
 * The name promises a condition ("while I am inside this app"), and that is what this gate
 * delivers. After a real entry into the target package, every wake-up inside that stay is
 * granted, so a rule that waits for a control which only appears a moment later can still fire,
 * and a control that goes away and comes back is handled again without leaving the app.
 *
 * Whether the body should act again is **the rule's own business**, never this gate's. If the
 * control is on screen and the conditions hold, it acts; if the control is gone, the body's own
 * `如果` fails and the launch simply ends. Counting wake-ups here would mean the software
 * second-guessing the rule the user wrote.
 *
 * Running one at a time is the resident scheduler's job, not this gate's: a resident task that is
 * still executing receives new events as forwarded events rather than starting a second run
 * (`ResidentTaskScheduler` logs "task already executing, forward events").
 *
 * This stays distinct from 「处于应用程序内」(`EventFilter(EVENT_ON_CONTENT_CHANGED)`), which is driven
 * by content-change events alone. This gate is armed only by a **real entry** into the target
 * package; "the target happens to be foreground" is never treated as an entry on its own.
 *
 * Leaving the package disarms the gate; a genuine re-entry arms it again. An unknown live package
 * never fabricates a departure, and the entry memory in
 * [top.xjunz.tasker.engine.runtime.ForegroundEntryState] — including its causal barrier — is
 * untouched.
 *
 * The sustained verdict is only used when the gate is followed by a body ([hasBodyAfter]). Applied
 * as a bare applet — no successor to run — the gate keeps its original one-shot edge contract
 * exactly, because there is nothing for a sustained verdict to enable.
 *
 * Genuine package-enter events remain a fallback when the live root is unavailable.
 *
 * @author xjunz 2024/02/01
 */
class PkgEnteredFilter : Applet() {

    override var relation: Int = REL_OR

    override val isEventGate: Boolean get() = true

    override val requiresForegroundEntryObservation: Boolean get() = true

    /** A real entry into the target package was observed and it has not been left since. */
    private var armed = false

    override suspend fun prepareRuntime(runtime: TaskRuntime) {
        runtime.observeForegroundEntry()
    }

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        val targetPkg = values.values.firstOrNull()?.toString()
        val snapshot = runtime.observeForegroundEntry()
        val foreground = snapshot.livePackage
        val live = snapshot.liveForeground()
        // Keep the diagnostic prefix and fields; hit is the level, edge is the verdict.
        val hit = targetPkg != null && snapshot.foreground?.packageName == targetPkg
        val entered = targetPkg != null && snapshot.entry?.packageName == targetPkg
        val inTarget = targetPkg != null && live?.packageName == targetPkg
        val hasBody = hasBodyAfter()

        // Stay bookkeeping from real entry/exit evidence only. An unknown live package must not
        // fabricate a departure, and being foreground is not by itself an entry.
        if (live != null && !inTarget) {
            armed = false
        }
        if (entered) {
            armed = true
        }

        // Level verdict: still inside the target package and entered for real. The entry edge
        // keeps its old meaning and is granted once per real entry.
        val sustained = hasBody && inTarget && armed
        val granted = entered || sustained
        logcat(
            "PkgEnteredFilter: foreground=$foreground target=$targetPkg hit=$hit " +
                    "events=${runtime.events?.map { it.type }} " +
                    "edge=$entered last=${snapshot.previousPackage} " +
                    "sustained=$sustained granted=$granted armed=$armed body=$hasBody"
        )
        if (!granted) return AppletResult.EMPTY_FAILURE
        val referent = if (entered) snapshot.entry else live
        return referent?.asComponentInfoWrapper()?.asResult() ?: AppletResult.EMPTY_FAILURE
    }

    /**
     * Whether this gate is a real 「当」 trigger with something to run after it.
     *
     * Recognition is deliberately narrow: the gate must sit inside a [When] (that is how the
     * editor builds a 「当」 trigger) and that [When] must have a following peer — the 「那么」 /
     * 「如果」 body. Anything else (a bare gate in a flat flow, a gate used as a plain peer of
     * other criteria) keeps the original one-shot edge contract, because there is no body whose
     * late-appearing state a sustained verdict could help, and inventing level semantics there
     * would change rules that never asked for them.
     */
    private fun hasBodyAfter(): Boolean {
        var node: Applet = this
        var triggerWhen: When? = null
        var depth = 0
        while (depth++ <= MAX_FLOW_NESTED_DEPTH) {
            val flow = node.parent ?: break
            if (flow is When) {
                triggerWhen = flow
                break
            }
            node = flow
        }
        val trigger = triggerWhen?.parent ?: return false
        return trigger.indexOf(triggerWhen) < trigger.lastIndex
    }
}