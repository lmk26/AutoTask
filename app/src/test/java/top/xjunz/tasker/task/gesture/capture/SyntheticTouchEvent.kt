/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

/**
 * 合成的触摸事件源（**只用于测试**，不依赖 `android.*`）。
 *
 * ## 为什么需要它
 *
 * 真实的 `MotionEvent` 只能在真机上产生，所以多指跟踪的测试必须有一层
 * **可编程的**事件源。本类按 `MotionEvent` 的语义实现 [TouchEventSource]：
 *
 * - `pointerIndex` 与 `pointerId` **分离**：事件里给的是「本次事件的指针顺序」，
 *   `pointerId` 可以任意重排 —— 这正是 §C.1 关键点 2 要防的坑。
 * - 一个事件 = `historySize` 个**历史时间片** + 1 个**当前时间片**，
 *   每个时间片带自己的时间戳（§C.2 的双层循环）。
 * - `view` 坐标与 `raw`（屏幕绝对）坐标之间有一个**全局偏移**，
 *   对所有手指相同（§C.2 的定稿）。
 *
 * 坐标一律用**整数**给，保证浮点加减不会引入 1 ULP 误差，
 * 从而让「新旧逐字节相同」的差分断言是可信的。
 */
class SyntheticTouchEvent(
    /** `MotionEvent.getActionMasked()`。 */
    override val actionMasked: Int,
    /** `MotionEvent.getActionIndex()`。 */
    override val actionIndex: Int,
    /**
     * 本次事件的指针顺序：`pointerIndex -> pointerId`。
     *
     * 同一根手指在后续事件里可以出现在不同的下标上（pointerIndex 会重排），
     * 但 `pointerId` 不变。
     */
    val pointerOrder: List<Int>,
    /**
     * 时间片列表：`frames[0]` 是最早的历史片，`frames.last()` 是当前片。
     */
    val frames: List<SyntheticFrame>,
    /** view 在屏幕上的 x 偏移（所有手指相同）。 */
    val viewOffsetX: Int = 0,
    /** view 在屏幕上的 y 偏移（所有手指相同）。 */
    val viewOffsetY: Int = 0,
) : TouchEventSource {

    override val pointerCount: Int get() = pointerOrder.size

    override val historySize: Int get() = frames.size - 1

    override val eventTime: Long get() = frames.last().time

    override fun pointerIdAt(pointerIndex: Int): Int = pointerOrder[pointerIndex]

    override fun viewXAt(pointerIndex: Int): Float =
        (absoluteX(frames.last(), pointerOrder[pointerIndex]) - viewOffsetX).toFloat()

    override fun viewYAt(pointerIndex: Int): Float =
        (absoluteY(frames.last(), pointerOrder[pointerIndex]) - viewOffsetY).toFloat()

    override fun historicalViewXAt(pointerIndex: Int, historyIndex: Int): Float =
        (absoluteX(frames[historyIndex], pointerOrder[pointerIndex]) - viewOffsetX).toFloat()

    override fun historicalViewYAt(pointerIndex: Int, historyIndex: Int): Float =
        (absoluteY(frames[historyIndex], pointerOrder[pointerIndex]) - viewOffsetY).toFloat()

    override fun historicalTimeAt(historyIndex: Int): Long = frames[historyIndex].time

    override val rawXOfFirstPointer: Float
        get() = absoluteX(frames.last(), pointerOrder[0]).toFloat()

    override val rawYOfFirstPointer: Float
        get() = absoluteY(frames.last(), pointerOrder[0]).toFloat()

    private fun absoluteX(frame: SyntheticFrame, pointerId: Int): Int =
        frame.positions[pointerId]?.first ?: 0

    private fun absoluteY(frame: SyntheticFrame, pointerId: Int): Int =
        frame.positions[pointerId]?.second ?: 0
}

/**
 * 一个时间片：同一时刻所有在场手指的位置（屏幕绝对坐标）。
 *
 * @param time 该时间片的时间戳（ms）
 * @param positions `pointerId -> (x, y)`，屏幕绝对坐标
 */
data class SyntheticFrame(
    val time: Long,
    val positions: Map<Int, Pair<Int, Int>>,
)
