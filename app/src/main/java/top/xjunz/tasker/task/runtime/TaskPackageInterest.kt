/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import top.xjunz.tasker.engine.applet.action.Action
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Do
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.If
import top.xjunz.tasker.engine.applet.base.RootFlow
import top.xjunz.tasker.engine.applet.base.When
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.task.applet.flow.PreloadFlow
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.task.applet.action.PauseUntilNextEnter
import top.xjunz.tasker.task.applet.criterion.BluetoothConnectedFilter
import top.xjunz.tasker.task.applet.criterion.BluetoothDisconnectedFilter
import top.xjunz.tasker.task.applet.criterion.EventFilter
import top.xjunz.tasker.task.applet.criterion.ManualTriggerFilter
import top.xjunz.tasker.task.applet.criterion.ToSpecifiedTimeFilter
import top.xjunz.tasker.task.applet.flow.TimeFlow

/**
 * A hard event-package dependency, or null (never an empty set) to admit every package.
 * PkgEnteredFilter was the only contributor. It now observes live foreground transitions,
 * so its literal target is NOT an event-package dependency: foreign batches can report a
 * departure, or arrive while the target is already foreground. No safe hard scope remains
 * among the supported applets. Preserve the cache/API without inventing one.
 */
fun XTask.requiredPackages(): Set<String>? {
    if (isRequiredPackagesComputed) return requiredPackagesCache
    return synchronized(this) {
        if (!isRequiredPackagesComputed) {
            requiredPackagesCache = null
            isRequiredPackagesComputed = true
        }
        requiredPackagesCache
    }
}

/**
 * Pure event dependencies, or null to fail open. A live entry gate makes the WHOLE task
 * unconstrained, even beside other triggers: ticks/windows/foreign content may be its only
 * chance to observe an entry. Disabled applets do not contribute; unknown gates and an
 * incomplete (depth-limited) traversal cannot safely impose a hard constraint.
 */
fun XTask.requiredEventTypes(): Set<Int>? {
    if (isRequiredEventTypesComputed) return requiredEventTypesCache
    return synchronized(this) {
        if (!isRequiredEventTypesComputed) {
            requiredEventTypesCache = flow?.let { collectRequiredEventTypes(it) }
            // Publish the complete value before the volatile computed flag.
            isRequiredEventTypesComputed = true
        }
        requiredEventTypesCache
    }
}

/** Separate from event-package interest: this is a necessary INITIAL live-app condition. */
internal data class ContentChangeCurrentAppScope(val packageName: String)

/**
 * Deliberately recognize only the normal, straight-line editor form. Raw indexes matter:
 * Flow executes element zero with either AND or OR (EventFilter defaults to OR).
 * An unknown shape, hook-bearing pre-action, disabled index, dynamic value, or ambiguous
 * referent must cost an ordinary launch, not an incorrectly skipped user rule.
 */
internal fun XTask.contentChangeCurrentAppScope(): ContentChangeCurrentAppScope? {
    val root = flow ?: return null
    if (root.javaClass != RootFlow::class.java || !root.isEnabled || root.isInverted
        || root.size != 4 || root.references.isNotEmpty() || root.values.isNotEmpty()
    ) return null
    val preload = root[0] as? PreloadFlow ?: return null
    val whenFlow = root[1] as? When ?: return null
    val ifFlow = root[2] as? If ?: return null
    val doFlow = root[3] as? Do ?: return null
    if (whenFlow.javaClass != When::class.java || ifFlow.javaClass != If::class.java
        || doFlow.javaClass != Do::class.java
    ) return null
    val controls = listOf(preload, whenFlow, ifFlow, doFlow)
    if (controls.any { !it.isEnabled || it.isInverted || it.references.isNotEmpty()
                || it.values.isNotEmpty() || it.requiresForegroundEntryObservation
                || it.isEventGate }
        || !preload.isEmpty() || whenFlow.size != 1 || ifFlow.isEmpty() || doFlow.isEmpty()
        || !doFlow.isAnd
    ) return null
    val trigger = whenFlow[0] as? EventFilter ?: return null
    if (!trigger.isEnabled || trigger.isInverted || trigger.isAnyway
        || trigger.eventType != Event.EVENT_ON_CONTENT_CHANGED
        // AppletOrdinal is a category, NOT the applet identity assigned by the registry.
        || trigger.registryId != 0x0F
        || trigger.appletId != ("contentChanged".hashCode() and 0xFFFF)
        || trigger.references.isNotEmpty() || trigger.values.isNotEmpty()
    ) return null
    var targetName: String? = null
    var packageName: String? = null
    for ((index, condition) in ifFlow.withIndex()) {
        if (condition !is Criterion<*, *> || !condition.isEnabled || condition.isInverted
            || condition.isAnyway || (index != 0 && !condition.isAnd)
            || condition.requiresForegroundEntryObservation || condition.isEventGate
            || condition.registryId != 0x10
            || condition.appletId != ("isCertainApp".hashCode() and 0xFFFF)
            || condition.references.keys != setOf(0)
        ) return null
        val name = condition.references[0]?.takeIf { it.isNotEmpty() } ?: return null
        // Criterion.getMatchValue uses insertion-order values, not specifically values[0].
        val pkg = (condition.values.values.firstOrNull() as? String)
            ?.takeIf { it.isNotBlank() } ?: return null
        if (targetName != null && (targetName != name || packageName != pkg)) return null
        targetName = name
        packageName = pkg
    }
    // Flat actions are unreachable when the mandatory If fails. Reject other control
    // structures/deep trees rather than infer their hooks or re-registration behavior.
    for ((index, action) in doFlow.withIndex()) {
        if (action !is Action || !action.isEnabled || action.isInverted || action.isAnyway
            || (index != 0 && !action.isAnd) || action.isEventGate
            || action.requiresForegroundEntryObservation
        ) return null
    }
    val all = listOf(root) + controls + whenFlow.toList() + ifFlow.toList() + doFlow.toList()
    val bindings = all.flatMap { applet ->
        applet.referents.filterValues { it == targetName }.map { applet to it.key }
    }
    if (bindings.size != 1) return null
    val (provider, which) = bindings.single()
    if (which != 0 || (provider !== preload && provider !== trigger)) return null
    return ContentChangeCurrentAppScope(requireNotNull(packageName))
}

private fun collectRequiredEventTypes(root: Flow): Set<Int>? {
    if (!root.isEnabled || root.isEventGate || root.requiresForegroundEntryObservation) return null
    val types = LinkedHashSet<Int>(2)
    if (!collectRequiredEventTypes(root, 0, types)) return null
    return types.takeIf { it.isNotEmpty() }
}

private fun collectRequiredEventTypes(flow: Flow, depth: Int, into: MutableSet<Int>): Boolean {
    if (depth > Applet.MAX_FLOW_NESTED_DEPTH) return false
    for (applet in flow) {
        if (!applet.isEnabled) continue
        if (applet.requiresForegroundEntryObservation) return false
        // PauseUntilNextEnter is an If, but still consumes genuine enter events only.
        when (applet) {
            is EventFilter -> into.add(applet.eventType)
            is ManualTriggerFilter -> into.add(Event.EVENT_ON_MANUAL_TRIGGER)
            is BluetoothConnectedFilter -> into.add(Event.EVENT_ON_BLUETOOTH_CONNECTED)
            is BluetoothDisconnectedFilter -> into.add(Event.EVENT_ON_BLUETOOTH_DISCONNECTED)
            is ToSpecifiedTimeFilter -> into.add(Event.EVENT_ON_TICK)
            is TimeFlow -> {
                into.add(Event.EVENT_ON_TICK)
                if (!collectRequiredEventTypes(applet, depth + 1, into)) return false
            }
            is PauseUntilNextEnter -> into.add(Event.EVENT_ON_PACKAGE_ENTERED)
            is Flow -> {
                if (applet.isEventGate) return false
                if (!collectRequiredEventTypes(applet, depth + 1, into)) return false
            }
            else -> {
                // A gate that *declares* the event type it consumes is scoped to exactly that type.
                // Without this, such a gate fell through to `isEventGate -> return false`, which
                // ABANDONS type filtering entirely: one battery rule was measured waking up on 159
                // content-change events, 123 ticks and 17 others, failing at the gate every time.
                val declared = applet.declaredEventType
                if (declared != null) into.add(declared)
                else if (applet.isEventGate) return false
            }
        }
    }
    return true
}
