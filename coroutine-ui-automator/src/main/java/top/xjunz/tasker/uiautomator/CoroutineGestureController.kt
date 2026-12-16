/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.uiautomator

import androidx.test.uiautomator.PointerGesture
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.ReplaySupport

/**
 * @author xjunz 2023/02/15
 */
abstract class CoroutineGestureController internal constructor(val bridge: CoroutineUiAutomatorBridge) {

    abstract suspend fun performSinglePointerGesture(gesture: PointerGesture): Boolean

    /**
     * 这条通道上回放多指手势的可行度（阶段 3，DESIGN.md §D.5）。
     *
     * 调用方（`SerializableInputEvent.execute()`）在派发前用它决定「能不能跑」，
     * 这样「无障碍通道不支持错开抬起」不会以异常/静默错动作的形式暴露给用户。
     */
    abstract fun multiTouchSupport(gesture: MultiTouchGesture): ReplaySupport

    /**
     * 回放一条（可能是多指的）手势。
     *
     * ⚠️ 单指**不**走这里 —— 单指继续走 [performSinglePointerGesture] 的旧路径，
     * 保证 1.6.9.24 的行为一字不变（硬约束 2）。本方法的实现只需正确处理 N ≥ 1，
     * 调用方负责「只有多指才进来」。
     *
     * @return 是否整条手势都派发成功
     */
    abstract suspend fun performMultiPointerGesture(gesture: MultiTouchGesture): Boolean

}
