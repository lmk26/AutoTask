/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.base

/**
 * @author xjunz 2022/11/04
 */
abstract class ControlFlow : Flow() {

    override var relation: Int = REL_ANYWAY
        set(value) {
            check(value == REL_ANYWAY)
            field = REL_ANYWAY
        }

    /** [relation] is pinned to [REL_ANYWAY] by the setter above, so it must not cycle. */
    final override val isRelationFixed: Boolean = true

    final override var isInvertible: Boolean = false
}