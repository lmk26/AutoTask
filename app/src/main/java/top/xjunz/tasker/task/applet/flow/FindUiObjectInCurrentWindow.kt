/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.uiAutomation

/**
 * Searches for a widget satisfying the child rules within the current
 * window root, without requiring a reference argument.
 *
 * @author xjunz 2024/11/10
 */
class FindUiObjectInCurrentWindow : ContainsUiObject() {

    override fun getUiObjectSearchRoot(runtime: TaskRuntime): AccessibilityNodeInfo? {
        return uiAutomation.rootInActiveWindow
    }
}