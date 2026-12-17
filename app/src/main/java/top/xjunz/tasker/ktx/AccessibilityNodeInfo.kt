/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ktx

import android.annotation.SuppressLint
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo

/**
 * @author xjunz 2022/07/31
 */
@SuppressLint("CheckResult")
fun AccessibilityNodeInfo.getVisibleBoundsIn(bounds: Rect): Rect {
    val nodeRect: Rect = getVisibleBoundsInScreen(bounds)

    // is the targeted node within a scrollable container?
    // nothing to adjust for so return the node's Rect as is
    val scrollableParentNode = getScrollableParent() ?: return nodeRect

    // Scrollable parent's visible bounds
    val parentRect: Rect = scrollableParentNode.getVisibleBoundsInScreen(bounds)
    // adjust for partial clipping of targeted by parent node if required
    nodeRect.intersect(parentRect)
    return nodeRect
}

@SuppressLint("CheckResult")
private fun AccessibilityNodeInfo.getVisibleBoundsInScreen(bounds: Rect): Rect {
    val nodeRect = Rect()
    getBoundsInScreen(nodeRect)
    val displayRect = Rect(0, 0, bounds.width(), bounds.height())
    nodeRect.offset(-bounds.left, -bounds.top)
    nodeRect.intersect(displayRect)
    return nodeRect
}

fun AccessibilityNodeInfo.dup(): AccessibilityNodeInfo {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        AccessibilityNodeInfo(this)
    } else {
        @Suppress("DEPRECATION")
        AccessibilityNodeInfo.obtain(this)
    }
}

private fun AccessibilityNodeInfo.getScrollableParent(): AccessibilityNodeInfo? {
    var parent: AccessibilityNodeInfo? = this
    while (parent != null) {
        parent = parent.parent
        if (parent != null && parent.isScrollable) {
            return parent
        }
    }
    return null
}

/**
 * Per-search options for the UI-object search below.
 *
 * The original app exposes two toggles on this, and both matter:
 *  - [includeInvisible]: also match nodes that are not `isVisibleToUser` (e.g. off-screen list
 *    items inside a scroll container, or views deliberately hidden from accessibility).
 *  - [optimizeSpeed]: the original app's "allow optimizing search speed" switch. It is a hint,
 *    not a filter: the walk below already visits every candidate node exactly once (a leaf is
 *    never descended into, and a matched child is returned immediately), so there is no extra
 *    work left for this hint to remove. It must never shorten the traversal — the previous
 *    implementation broke out of the sibling loop whenever the *current* child did not match,
 *    which skipped every remaining sibling and made the switch hide perfectly good matches
 *    (e.g. the second button in a row). Turning it on must not change *which* node is found.
 */
data class UiSearchOptions(
    val includeInvisible: Boolean = false,
    val optimizeSpeed: Boolean = false,
)

/**
 * Counters collected while walking the tree in [findFirstWithOptions].
 *
 * Purely diagnostic: the walk itself never behaves differently when [stats] is absent, so
 * existing callers are unaffected. [ContainsUiObject] passes one in so that a failed search can
 * log *why* it failed (`adb logcat -s UiSearch`), which is the only way to tell "the node was
 * never handed to the matcher" apart from "the node matched nothing".
 */
class UiSearchStats {

    /** Every node the walk looked at, including the ones dropped by the visibility filter. */
    var visited = 0

    /** Nodes dropped because `isVisibleToUser` was false while `includeInvisible` was off. */
    var skippedInvisible = 0

    /** Nodes actually handed to the caller's `condition`. */
    var candidates = 0

    /**
     * Optional hook, invoked for every node dropped by the visibility filter. It exists to make
     * the "is `isVisibleToUser` misreporting?" question answerable: the sampled node can be
     * described (class, view id, content description) exactly as the matcher would have seen it.
     */
    var onInvisibleSkip: ((AccessibilityNodeInfo) -> Unit)? = null
}

suspend fun AccessibilityNodeInfo.findFirst(
    checkSelf: Boolean,
    condition: suspend (AccessibilityNodeInfo) -> Boolean
): AccessibilityNodeInfo? {
    // `stats` sits between `options` and `condition` (see its doc), so name the lambda here
    // instead of relying on positional order.
    return findFirstWithOptions(checkSelf, UiSearchOptions(), condition = condition)
}

suspend fun AccessibilityNodeInfo.findFirstWithOptions(
    checkSelf: Boolean,
    options: UiSearchOptions,
    stats: UiSearchStats? = null,
    condition: suspend (AccessibilityNodeInfo) -> Boolean
): AccessibilityNodeInfo? {
    // An invisible node is skipped, not treated as the end of the search: its subtree can
    // still contain visible matches (a hidden wrapper around a shown button is a common
    // layout). `includeInvisible` simply disables this filter.
    val selfUsable = options.includeInvisible || isVisibleToUser
    if (checkSelf) {
        if (stats != null) stats.visited++
        if (!selfUsable) {
            if (stats != null) {
                stats.skippedInvisible++
                stats.onInvisibleSkip?.invoke(this)
            }
        } else {
            if (stats != null) stats.candidates++
            if (condition(this)) {
                return this
            }
        }
    }
    for (i in 0 until childCount) {
        val child = getChild(i) ?: continue
        if (stats != null) stats.visited++
        if (!options.includeInvisible && !child.isVisibleToUser) {
            if (stats != null) {
                stats.skippedInvisible++
                stats.onInvisibleSkip?.invoke(child)
            }
            continue
        }
        if (stats != null) stats.candidates++
        if (condition(child)) {
            return child
        }
        if (child.childCount > 0) {
            val ret = child.findFirstWithOptions(false, options, stats, condition)
            if (ret != null) return ret
        }
    }
    return null
}


fun AccessibilityNodeInfo.ensureRefresh() {
    runCatching {
        if (className == null) {
            // This node is not even sealed. This happens on some devices.
            return@runCatching
        }
        refresh()
    }.let {}
}

