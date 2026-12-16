/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import android.view.MotionEvent

/**
 * [MotionEvent] → [TouchEventSource] 的适配器。
 *
 * 这是本包**唯一**带 `android.*` 依赖的文件。多指跟踪、时间轴、RDP 全在
 * 无 android 依赖的文件里，因此可以脱离 Gradle 单独编译 + 跑测试。
 *
 * ## 关于 `getRawX(pointerIndex)`
 *
 * `MotionEvent.getRawX(int)` 是 **API 29+** 才有的，而本工程
 * `min_sdk_version = 24`。所以历史点只能用「view 坐标 + 全局偏移」计算
 * （DESIGN.md §C.2 的定稿）：偏移由第 0 根手指的
 * `rawX - getX(0)` 求出，对所有手指相同。
 */
class MotionEventSource(private val event: MotionEvent) : TouchEventSource {

    override val actionMasked: Int
        get() = event.actionMasked

    override val actionIndex: Int
        get() = event.actionIndex

    override val pointerCount: Int
        get() = event.pointerCount

    override val historySize: Int
        get() = event.historySize

    override val eventTime: Long
        get() = event.eventTime

    override fun pointerIdAt(pointerIndex: Int): Int = event.getPointerId(pointerIndex)

    override fun viewXAt(pointerIndex: Int): Float = event.getX(pointerIndex)

    override fun viewYAt(pointerIndex: Int): Float = event.getY(pointerIndex)

    override fun historicalViewXAt(pointerIndex: Int, historyIndex: Int): Float =
        event.getHistoricalX(pointerIndex, historyIndex)

    override fun historicalViewYAt(pointerIndex: Int, historyIndex: Int): Float =
        event.getHistoricalY(pointerIndex, historyIndex)

    override fun historicalTimeAt(historyIndex: Int): Long =
        event.getHistoricalEventTime(historyIndex)

    override val rawXOfFirstPointer: Float
        get() = event.rawX

    override val rawYOfFirstPointer: Float
        get() = event.rawY
}
