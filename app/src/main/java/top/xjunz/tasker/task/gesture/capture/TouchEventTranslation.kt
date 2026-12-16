/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

/**
 * 触摸事件的**平台无关视图**（DESIGN.md §C.1 / §C.2）。
 *
 * ## 为什么要有这一层
 *
 * `MotionEvent` 只能活在 `:app` 里（有 `android.*` 依赖），而**多指跟踪逻辑本身**
 * 必须能脱离 Gradle 单独编译 + 跑测试（本工程的 kapt 在 UnitTest 变体上是坏的，
 * `gradlew test*UnitTest` 跑不起来 —— 见阶段 1 的实测）。
 *
 * 所以把「读 `MotionEvent`」和「按事件语义跟踪手指」拆成两层：
 *
 * - [TouchEventSource]：只暴露**语义**（哪个 action、第几根手指、坐标、时间）；
 *   `MotionEvent` 的实现见 `MotionEventSource.kt`（本包内唯一带 android 依赖的文件）。
 * - [TouchEventTranslator]：纯函数，把一个事件翻译成 [TouchObservation]。
 *
 * 这样翻译层与多指跟踪层都能用**假的** [TouchEventSource] 离线测，
 * 包括「pointerIndex 重排但 pointerId 稳定」这种最容易写错的场景。
 */
interface TouchEventSource {

    /** 与 `MotionEvent.getActionMasked()` 同义。 */
    val actionMasked: Int

    /** 与 `MotionEvent.getActionIndex()` 同义；只在 POINTER_DOWN / POINTER_UP 有意义。 */
    val actionIndex: Int

    /** 与 `MotionEvent.getPointerCount()` 同义。 */
    val pointerCount: Int

    /** 与 `MotionEvent.getHistorySize()` 同义。 */
    val historySize: Int

    /** 与 `MotionEvent.getEventTime()` 同义。 */
    val eventTime: Long

    /** 与 `MotionEvent.getPointerId(pointerIndex)` 同义。 */
    fun pointerIdAt(pointerIndex: Int): Int

    /** 与 `MotionEvent.getX(pointerIndex)` 同义（view 相对坐标）。 */
    fun viewXAt(pointerIndex: Int): Float

    /** 与 `MotionEvent.getY(pointerIndex)` 同义（view 相对坐标）。 */
    fun viewYAt(pointerIndex: Int): Float

    /** 与 `MotionEvent.getHistoricalX(pointerIndex, historyIndex)` 同义。 */
    fun historicalViewXAt(pointerIndex: Int, historyIndex: Int): Float

    /** 与 `MotionEvent.getHistoricalY(pointerIndex, historyIndex)` 同义。 */
    fun historicalViewYAt(pointerIndex: Int, historyIndex: Int): Float

    /** 与 `MotionEvent.getHistoricalEventTime(historyIndex)` 同义。 */
    fun historicalTimeAt(historyIndex: Int): Long

    /**
     * `pointerIndex == 0` 这一根手指**当前批次**的屏幕绝对坐标。
     *
     * 只暴露第 0 根是有意的：`MotionEvent.getRawX(int)` 是 **API 29+** 才有的，
     * 本工程 `min_sdk_version = 24`，所以历史点只能用「view 坐标 + 全局偏移」算
     * （DESIGN.md §C.2 的定稿）。第 0 根的 raw 坐标在任何 API 上都有
     * （`MotionEvent.getRawX()`），它用来求那个全局偏移。
     */
    val rawXOfFirstPointer: Float

    /** @see rawXOfFirstPointer */
    val rawYOfFirstPointer: Float
}

/**
 * 触摸 action 常量（与 `MotionEvent` 的常量同值，但不带 android 依赖）。
 */
object TouchActions {
    const val DOWN = 0
    const val UP = 1
    const val MOVE = 2
    const val CANCEL = 3
    const val POINTER_DOWN = 5
    const val POINTER_UP = 6
}

/**
 * 把一个触摸事件翻译成 [TouchObservation]（DESIGN.md §C.1 / §C.2）。
 *
 * ## 关键点 1：`actionIndex` 只在 POINTER_DOWN / POINTER_UP 有意义
 *
 * 其它 action 必须遍历 `pointerCount`，用 `actionIndex` 取手指会取错。
 *
 * ## 关键点 2：历史点要双层循环
 *
 * 一次 `ACTION_MOVE` 里有 `historySize` 个历史批次 + 1 个当前批次，
 * **每个批次里的所有手指共享同一个时间戳**。所以批次是「时间片」，
 * 不能摊平成一个点列表（那样会丢掉「同时性」，多指时间轴会被放大 N 倍）。
 *
 * ## 关键点 3：坐标换算
 *
 * `getHistoricalX(pointerIndex, h)` / `getX(pointerIndex)` 是 **view 相对**坐标，
 * 屏幕绝对坐标要加上「view 在屏幕上的偏移」。这个偏移对**所有手指相同**
 * （它只取决于 view 的位置），所以可以用第 0 根手指的
 * `rawX - viewX` 求一次，然后所有手指复用。
 *
 * ⚠️ 第 0 根手指**当前批次**的坐标直接用 `rawXOfFirstPointer`，
 * 不走「view 坐标 + 偏移」—— 这样单指路径与 1.6.9.24 **逐字节相同**
 * （旧版用的就是 `event.rawX.toInt()`，浮点加法可能有 1 ULP 误差）。
 */
object TouchEventTranslator {

    /**
     * 翻译一个事件。
     *
     * @return 翻译结果；action 不认识时返回 null（调用方应原样忽略该事件）。
     */
    fun translate(source: TouchEventSource): TouchObservation? {
        return when (source.actionMasked) {
            TouchActions.DOWN -> TouchObservation(
                TouchAction.DOWN,
                listOf(TouchBatch(source.eventTime, listOf(pointOf(source, source.actionIndex))))
            )

            TouchActions.POINTER_DOWN -> TouchObservation(
                TouchAction.POINTER_DOWN,
                listOf(TouchBatch(source.eventTime, listOf(pointOf(source, source.actionIndex))))
            )

            TouchActions.UP -> TouchObservation(
                TouchAction.UP,
                listOf(TouchBatch(source.eventTime, listOf(pointOf(source, source.actionIndex))))
            )

            TouchActions.POINTER_UP -> TouchObservation(
                TouchAction.POINTER_UP,
                listOf(TouchBatch(source.eventTime, listOf(pointOf(source, source.actionIndex))))
            )

            TouchActions.CANCEL -> TouchObservation(TouchAction.CANCEL, emptyList())

            TouchActions.MOVE -> translateMove(source)

            else -> null
        }
    }

    /**
     * 一次 `ACTION_MOVE` = `historySize` 个历史时间片 + 1 个当前时间片。
     *
     * 每个时间片包含**当时所有在场手指**的位置（同一时刻 → 同一个 `t`）。
     */
    private fun translateMove(source: TouchEventSource): TouchObservation {
        val offsetX = source.rawXOfFirstPointer - source.viewXAt(0)
        val offsetY = source.rawYOfFirstPointer - source.viewYAt(0)
        val batches = ArrayList<TouchBatch>(source.historySize + 1)
        for (h in 0 until source.historySize) {
            val points = ArrayList<TouchPoint>(source.pointerCount)
            for (pi in 0 until source.pointerCount) {
                val x = (source.historicalViewXAt(pi, h) + offsetX).toInt()
                val y = (source.historicalViewYAt(pi, h) + offsetY).toInt()
                points.add(
                    TouchPoint(
                        pointerId = source.pointerIdAt(pi),
                        pointerIndex = pi,
                        x = x,
                        y = y,
                    )
                )
            }
            batches.add(TouchBatch(source.historicalTimeAt(h), points))
        }
        // 当前批次
        val current = ArrayList<TouchPoint>(source.pointerCount)
        for (pi in 0 until source.pointerCount) {
            val x: Int
            val y: Int
            if (pi == 0) {
                // 第 0 根手指走 raw 通道：与旧版 `event.rawX.toInt()` 逐位相同。
                x = source.rawXOfFirstPointer.toInt()
                y = source.rawYOfFirstPointer.toInt()
            } else {
                x = (source.viewXAt(pi) + offsetX).toInt()
                y = (source.viewYAt(pi) + offsetY).toInt()
            }
            current.add(
                TouchPoint(
                    pointerId = source.pointerIdAt(pi),
                    pointerIndex = pi,
                    x = x,
                    y = y,
                )
            )
        }
        batches.add(TouchBatch(source.eventTime, current))
        return TouchObservation(TouchAction.MOVE, batches)
    }

    /** 取某个 pointerIndex 的手指位置（用于 DOWN / UP 这类单点事件）。 */
    private fun pointOf(source: TouchEventSource, pointerIndex: Int): TouchPoint {
        val offsetX = source.rawXOfFirstPointer - source.viewXAt(0)
        val offsetY = source.rawYOfFirstPointer - source.viewYAt(0)
        val x: Int
        val y: Int
        if (pointerIndex == 0) {
            x = source.rawXOfFirstPointer.toInt()
            y = source.rawYOfFirstPointer.toInt()
        } else {
            x = (source.viewXAt(pointerIndex) + offsetX).toInt()
            y = (source.viewYAt(pointerIndex) + offsetY).toInt()
        }
        return TouchPoint(
            pointerId = source.pointerIdAt(pointerIndex),
            pointerIndex = pointerIndex,
            x = x,
            y = y,
        )
    }
}
