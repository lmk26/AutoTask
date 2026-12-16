/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Flow

/**
 * Peer-selection helpers backing the *全选* batch action.
 *
 * Multi-selection in the editor is restricted to children of one single parent
 * (`FlowEditorViewModel.multiSelect` refuses a cross-parent addition and warns the user), so
 * "select all" must mean "select every remaining sibling", never "select the whole flow". Keeping
 * the rule here — pure Kotlin — makes that constraint testable instead of buried in a click handler.
 *
 * This object has no Android dependency; it is exercised by the JVM production suite.
 *
 * @author chenyubo10665 2026/11/20
 */
object AppletSelectionSupport {

    /**
     * Siblings of [selection] that are not selected yet, in document order.
     *
     * Returns an empty list when [selection] is empty (nothing to expand from) or when its first
     * element has no parent (a detached rule cannot be extended into a peer selection).
     */
    fun selectablePeers(selection: List<Applet>): List<Applet> {
        val first = selection.firstOrNull() ?: return emptyList()
        val parent: Flow = first.parent ?: return emptyList()
        val selected = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Applet, Boolean>()
        )
        selected.addAll(selection)
        return parent.filter { it !in selected }
    }

    /**
     * Whether the selection already covers every child of its parent, i.e. "全选" would be a no-op.
     */
    fun isAllSelected(selection: List<Applet>): Boolean {
        if (selection.isEmpty()) return false
        val parent = selection.firstOrNull()?.parent ?: return false
        return selectablePeers(selection).isEmpty() && parent.isNotEmpty()
    }
}
