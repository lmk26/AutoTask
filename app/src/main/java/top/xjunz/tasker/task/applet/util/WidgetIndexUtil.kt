/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.util

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.tasker.ktx.ensureRefresh
import top.xjunz.tasker.service.uiAutomation

/**
 * Parses widget-location expressions and navigates the accessibility tree.
 *
 * Index path: "-1:2:3" walks from the root; negative = upward parent, positive = downward child.
 * Relative ref: "+1:-2" walks from a node; "+N" = N-th parent upward, "-N" = N-th child downward.
 *
 * @author xjunz 2024/11/10
 */
object WidgetIndexUtil {

    /**
     * Resolve an index path from the current window root.
     */
    fun resolveFromCurrentWindow(path: List<Int>): AccessibilityNodeInfo? {
        val root = uiAutomation.rootInActiveWindow ?: return null
        return resolveFromRoot(root, path)
    }

    /**
     * e.g. "-1:2:3" -> [-1, 2, 3], "+1:-2" -> [1, -2].
     */
    fun parsePath(expr: String): List<Int>? {
        val trimmed = expr.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.split(':').map { segment ->
            segment.trim().toIntOrNull() ?: return null
        }
    }

    /**
     * Resolve an index path starting from [root]. Positive = child index (1-based),
     * negative = parent layer (1-based).
     */
    fun resolveFromRoot(root: AccessibilityNodeInfo?, path: List<Int>): AccessibilityNodeInfo? {
        var node = root ?: return null
        node.ensureRefresh()
        for (step in path) {
            if (step < 0) {
                node = resolveParent(node, -step) ?: return null
            } else {
                node = resolveChild(node, step) ?: return null
            }
            node.ensureRefresh()
        }
        return node
    }

    /**
     * The N-th parent (1-based, i.e. step=1 is the direct parent).
     */
    fun resolveParent(node: AccessibilityNodeInfo, layer: Int): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        repeat(layer) {
            current = current?.parent
            current?.ensureRefresh()
        }
        return current
    }

    /**
     * The N-th child (1-based).
     */
    fun resolveChild(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? {
        if (index <= 0) return null
        val child = node.getChild(index - 1)
        child?.ensureRefresh()
        return child
    }

    /**
     * Compare two nodes by identity.
     */
    fun areSameNode(a: AccessibilityNodeInfo?, b: AccessibilityNodeInfo?): Boolean {
        return a === b || (a != null && b != null && a == b)
    }
}