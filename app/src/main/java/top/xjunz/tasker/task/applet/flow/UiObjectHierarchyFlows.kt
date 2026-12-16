/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.tasker.task.applet.util.WidgetIndexUtil

/**
 * Matches when the direct parent of the target node satisfies the child rules.
 *
 * @author xjunz 2024/11/10
 */
class UiObjectParentMatches : UiObjectHierarchyFlow() {

    override fun candidates(source: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> {
        return sequenceOf(source.parent).filterNotNull()
    }
}

/**
 * Matches when any direct child of the target node satisfies the child rules.
 *
 * @author xjunz 2024/11/10
 */
class UiObjectChildMatches : UiObjectHierarchyFlow() {

    override fun candidates(source: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> {
        return sequence {
            for (i in 0 until source.childCount) {
                val child = source.getChild(i) ?: continue
                yield(child)
            }
        }
    }
}

/**
 * Matches when the N-th (1-based) direct child [WidgetIndexUtil.resolveChild] of
 * the target node satisfies the child rules.
 *
 * @author xjunz 2024/11/10
 */
class UiObjectChildAtIndexMatches : UiObjectHierarchyFlow() {

    override fun candidates(source: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> {
        val index = values.values.firstOrNull() as? Int ?: return emptySequence()
        return sequenceOf(WidgetIndexUtil.resolveChild(source, index)).filterNotNull()
    }
}

/**
 * Matches when the widget at a relative position (e.g. "+1:-2", see
 * [WidgetIndexUtil.parsePath]) from the target node satisfies the child rules.
 *
 * @author xjunz 2024/11/10
 */
class UiObjectRelativeMatches : UiObjectHierarchyFlow() {

    override fun candidates(source: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> {
        val expr = values.values.firstOrNull() as? String ?: return emptySequence()
        val path = WidgetIndexUtil.parsePath(expr) ?: return emptySequence()
        return sequenceOf(WidgetIndexUtil.resolveFromRoot(source, path)).filterNotNull()
    }
}