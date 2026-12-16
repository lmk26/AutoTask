/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.factory.AppletFactory
import top.xjunz.tasker.engine.applet.util.clone
import top.xjunz.tasker.engine.applet.util.depth

/**
 * Inserts a copied rule payload into a destination flow.
 *
 * The three positions mirror the existing insertion items in `applet_operation.xml`:
 * - [Position.BEFORE]  -> `item_add_before`: insert immediately before the anchor rule
 * - [Position.AFTER]   -> `item_add_after`: insert immediately after the anchor rule
 * - [Position.INSIDE]  -> `item_add_inside`: append as the last children of the anchor flow
 *
 * Guarantees:
 * - The payload is **deep cloned** on every call (the clipboard keeps one canonical payload, so
 *   pasting twice must yield two independent subtrees). See `Applet.clone`.
 * - Capacity (`Flow.maxSize`) and nesting depth (`Applet.MAX_FLOW_NESTED_DEPTH`) are validated
 *   *before* the tree is mutated, so a rejected paste leaves the destination untouched.
 * - References (`references`, string names) are re-audited after insertion in document order —
 *   exactly the order `RootFlow.checkInvalidReference` uses — and names that do not resolve are
 *   returned to the caller instead of being silently swallowed.
 *
 * This object has no Android dependency; it is exercised by the JVM production suite.
 *
 * @author chenyubo10665 2026/11/20
 */
object AppletClipboardPaster {

    enum class Position {
        BEFORE, AFTER, INSIDE
    }

    /** Why a paste was rejected. UI maps these to readable strings. */
    enum class Reason {
        /** Nothing to paste. */
        EMPTY_PAYLOAD,

        /** The anchor rule is not attached to a flow (e.g. it *is* the root flow). */
        TARGET_DETACHED,

        /** "Paste inside" on a rule that cannot hold children (an action/criterion). */
        TARGET_NOT_CONTAINER,

        /** "Paste inside" on a flow that never accepts children (e.g. PreloadFlow, maxSize == 0). */
        CONTAINER_NOT_ADDABLE,

        /** Destination flow has no room left. [Result.Failure.limit] carries its `maxSize`. */
        CAPACITY_EXCEEDED,

        /** Resulting tree would nest deeper than `Applet.MAX_FLOW_NESTED_DEPTH`. */
        TOO_DEEP,

        /** The anchor/payload do not belong to a single well-formed tree. */
        BROKEN_TREE,
    }

    sealed class Result {
        /**
         * @param inserted the freshly cloned applets now owned by the destination flow
         * @param unresolvedReferences reference names that no earlier referent provides; the
         *   caller must surface them to the user (the rules are usable only after the reference
         *   is re-pointed, and `RootFlow.checkInvalidReference` will flag them on save otherwise)
         */
        class Success(
            val inserted: List<Applet>,
            val unresolvedReferences: List<String>,
        ) : Result()

        class Failure(val reason: Reason, val limit: Int = -1) : Result()
    }

    /**
     * Paste [payload] relative to [target].
     *
     * @return [Result.Success] with the inserted clones, or [Result.Failure] if the destination
     *   cannot accept them (nothing is modified in that case).
     */
    fun paste(
        payload: List<Applet>,
        target: Applet,
        position: Position,
        factory: AppletFactory,
        /**
         * The destination task's root flow. Reference names are resolved against it in document
         * order, so the caller must pass the authoritative root rather than relying on parent
         * links that editor flows only rebuild lazily.
         */
        root: Flow,
    ): Result {
        if (payload.isEmpty()) return Result.Failure(Reason.EMPTY_PAYLOAD)

        val destination: Flow
        val insertIndex: Int
        when (position) {
            Position.BEFORE, Position.AFTER -> {
                val parent = target.parent
                    ?: return Result.Failure(Reason.TARGET_DETACHED)
                if (target.index < 0 || target.index >= parent.size) {
                    return Result.Failure(Reason.BROKEN_TREE)
                }
                destination = parent
                insertIndex = if (position == Position.BEFORE) target.index
                else target.index + 1
            }

            Position.INSIDE -> {
                val flow = target as? Flow
                    ?: return Result.Failure(Reason.TARGET_NOT_CONTAINER)
                if (flow.maxSize <= 0) return Result.Failure(Reason.CONTAINER_NOT_ADDABLE)
                destination = flow
                insertIndex = flow.size
            }
        }

        // Capacity is checked before mutating anything.
        val free = destination.maxSize - destination.size
        if (payload.size > free) {
            return Result.Failure(Reason.CAPACITY_EXCEEDED, destination.maxSize)
        }

        // Nesting depth: children of the destination sit one level below it. `hierarchy` shifts 7
        // bits per level into a Long, so at most MAX_FLOW_NESTED_DEPTH levels are encodable.
        val payloadDepth = payload.maxOf { it.subtreeDepth() }
        if (destination.depth + 1 + payloadDepth > Applet.MAX_FLOW_NESTED_DEPTH) {
            return Result.Failure(Reason.TOO_DEEP)
        }

        val clones = ArrayList<Applet>(payload.size)
        for (applet in payload) {
            val cloned = applet.clone(factory, false)
            cloned.parent = destination
            clones.add(cloned)
        }
        destination.addAll(insertIndex, clones)
        destination.forEachIndexed { index, applet ->
            applet.index = index
        }

        val unresolved = collectUnresolvedReferences(root, clones)
        return Result.Success(clones, unresolved)
    }

    /**
     * Collect reference names used inside [inserted] subtrees that no earlier referent provides.
     *
     * The traversal replicates `RootFlow.checkInvalidReference`: an applet may only consume
     * referents produced by applets that come *before* it in document order (the root's own
     * referents are pre-seeded by that method's caller, here by the root walk itself).
     */
    fun collectUnresolvedReferences(root: Flow, inserted: Collection<Applet>): List<String> {
        if (inserted.isEmpty()) return emptyList()
        val watched = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Applet, Boolean>()
        )
        inserted.forEach { markSubtree(it, watched) }
        val seen = LinkedHashSet<String>()
        val missing = LinkedHashSet<String>()
        audit(root, seen, watched, missing)
        return missing.toList()
    }

    private fun markSubtree(applet: Applet, out: MutableSet<Applet>) {
        out.add(applet)
        if (applet is Flow) applet.forEach { markSubtree(it, out) }
    }

    private fun audit(
        applet: Applet,
        seen: MutableSet<String>,
        watched: Set<Applet>,
        missing: MutableSet<String>,
    ) {
        if (applet in watched) {
            for (name in applet.references.values) {
                if (name !in seen) missing.add(name)
            }
        }
        seen.addAll(applet.referents.values)
        if (applet is Flow) {
            applet.forEach { audit(it, seen, watched, missing) }
        }
    }

    private fun Applet.subtreeDepth(): Int {
        var max = 0
        if (this is Flow) {
            forEach { child ->
                val depth = child.subtreeDepth() + 1
                if (depth > max) max = depth
            }
        }
        return max
    }
}
