/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

/**
 * 与平台无关的触摸观测（DESIGN.md §C.1 / §C.2）。
 *
 * ## 为什么要有这一层
 *
 * `MotionEvent` 只能活在 `:app` 里（有 `android.*` 依赖），而**采集逻辑本身**必须能
 * 脱离 Gradle 单独编译 + 跑单测（本工程的 kapt 在 UnitTest 变体上是坏的，
 * `gradlew test*UnitTest` 跑不起来）。
 *
 * 所以 `GestureRecorder` 只负责把 `MotionEvent` **翻译**成本文件里的观测，
 * 真正的多指跟踪 / 时间轴 / RDP 全在这个无 android 依赖的包里。
 */

/**
 * 触摸事件类型。
 *
 * ⚠️ 与 `MotionEvent` 的 `actionMasked` 一一对应（`getActionMasked()` 已经把
 * `ACTION_POINTER_DOWN(5)` / `ACTION_POINTER_UP(6)` 与 `ACTION_DOWN(0)` /
 * `ACTION_UP(1)` 区分开了）。
 */
enum class TouchAction {
    /** 第一根手指按下（`ACTION_DOWN`）。 */
    DOWN,

    /** 又一根手指按下（`ACTION_POINTER_DOWN`）。 */
    POINTER_DOWN,

    /** 移动（`ACTION_MOVE`）。 */
    MOVE,

    /** 某根手指抬起（`ACTION_POINTER_UP`）。 */
    POINTER_UP,

    /** 最后一根手指抬起（`ACTION_UP`）。 */
    UP,

    /** 取消（`ACTION_CANCEL`）。 */
    CANCEL,
}

/**
 * 一根手指在某个时刻的位置。
 *
 * @param pointerId 系统的 `pointerId` —— **不是** `pointerIndex`！
 *   `pointerIndex` 每次手指增减都会重排，`pointerId` 才稳定（DESIGN.md §C.1 第 2 条）。
 *   `pointerId` 是**跨手势唯一**的（一次触摸会话内有效），所以它是「指 id 稳定性」
 *   的唯一可靠依据。
 * @param pointerIndex 该指在这次事件里的下标（仅用于调试与颜色分配）
 * @param x 屏幕绝对坐标（已从 view 坐标换算）
 * @param y 屏幕绝对坐标
 */
data class TouchPoint(
    val pointerId: Int,
    val pointerIndex: Int,
    val x: Int,
    val y: Int,
)

/**
 * 一个**时间片**：某个时刻**所有在场手指**的位置。
 *
 * ## 为什么按「时间片」而不是按「点列表」组织
 *
 * `MotionEvent` 的语义（DESIGN.md §C.2 / §C.3）：
 *
 * - 一次 `ACTION_MOVE` 事件里，`historySize` 个历史批次 + 1 个当前点，
 *   **每个批次里的所有 pointer 共享同一个时间戳** `getHistoricalEventTime(h)`。
 * - 时间轴推进是**按批次**的，不是按 pointer 的。
 *
 * 如果把点摊平成一个列表，就会丢掉「哪些点属于同一时刻」这个信息，
 * 于是多指场景下每根手指都会各自把时钟推进一遍 → 时间轴被放大 N 倍。
 * 所以这里用 [TouchBatch] 保留批次结构。
 */
data class TouchBatch(
    /** 该批次的时间戳（`MotionEvent.getHistoricalEventTime(h)` 或 `eventTime`）。 */
    val t: Long,
    /** 该时刻所有在场手指的位置（同一时刻 → 同一个 `t`）。 */
    val points: List<TouchPoint>,
)

/**
 * 一次触摸事件的抽象。
 *
 * @param action 事件类型
 * @param batches 时间片列表，按时间递增。
 *   - `DOWN` / `POINTER_DOWN` / `UP` / `POINTER_UP`：只有 1 个批次。
 *   - `MOVE`：`historySize + 1` 个批次（历史批次在前，当前点在最后）。
 *   - `CANCEL`：0 个批次。
 */
data class TouchObservation(
    val action: TouchAction,
    val batches: List<TouchBatch>,
) {
    /** 便捷构造：单个时间片。 */
    constructor(action: TouchAction, t: Long, points: List<TouchPoint>) :
            this(action, listOf(TouchBatch(t, points)))
}
