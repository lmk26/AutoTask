/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.base

/**
 * @author xjunz 2022/12/14
 */
class ContainerFlow : Flow() {

    override var maxSize: Int = MAX_FLOW_CHILD_COUNT

    override var minSize: Int = 1

    override val supportsAnywayRelation: Boolean
        get() {
            var p = parent
            // Walk the ancestor chain. NOTE: the loop must advance with `p`, not re-test `parent`
            // (the old `while (parent != null)` would never terminate for a container whose
            // ancestors contain no `Do`/`If` before the root — e.g. the container produced by
            // "merge selected rules" at the top level).
            while (p != null) {
                if (p is Do) {
                    return true
                } else if (p is If) {
                    return false
                }
                p = p.parent
            }
            return false
        }

}