/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 回放通道。
 *
 * ## 为什么这个枚举放在 shared-library（而不是 `coroutine-ui-automator`）
 *
 * 它描述的是「**哪条注入通道**」，而不是某个 Android 类。把它放在纯 Kotlin 的
 * shared-library 里，能力判定（[ReplayCapability]）就能脱离 Gradle、脱离
 * `android.jar` 单独编译并跑断言 —— 那正是 DESIGN.md §H 的 R1 要求的
 * 「先把静态可达性算清楚」。
 *
 * 工程里两条通道的实例（静态可达性已核实）：
 *
 * | 通道 | 控制器 | 注入手段 | 谁 new 它 |
 * |---|---|---|---|
 * | [A11Y] | `A11yGestureController` | `AccessibilityService.dispatchGesture` | `A11yUiAutomatorBridge:24` |
 * | [PRIVILEGED] | `PrivilegedGestureController` | `UiAutomation.injectInputEvent(MotionEvent)` | `PrivilegedUiAutomatorBridge:23` |
 *
 * 两者都挂在 `CoroutineUiAutomatorBridge.gestureController`（唯一抽象属性）后面，
 * 所以「走哪条」在运行时由服务模式决定，不是阶段 3 新增的选择项。
 */
enum class ReplayPath {
    A11Y,
    PRIVILEGED,
}

/**
 * 一条多指手势在一条回放通道上的可行度（DESIGN.md §D.5）。
 */
enum class ReplaySupport {

    /**
     * 能如实还原：每根手指的按下时刻、抬起时刻、轨迹都与录制一致。
     */
    Full,

    /**
     * 能跑，但「先抬起的手指」被延长到手势结束（原地按住）。
     *
     * 语义代价：应用会看到「那根手指一直没抬」，例如双指缩放结束后多出一小段
     * 「两指都还在」。
     */
    DegradedExtendedTails,

    /**
     * 这条通道上做不到，应当**明确拒绝**（返回 false / 提示），而不是崩或静默跑错动作。
     */
    Unsupported,
}
