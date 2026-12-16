/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import top.xjunz.tasker.task.gesture.multitouch.MAX_TOTAL_POINTS
import top.xjunz.tasker.task.gesture.multitouch.RAW_MAX_TOTAL_POINTS

/**
 * 多指采集的核心状态机（DESIGN.md §C.1 / §C.2 / §C.3 / §C.4）。
 *
 * ## 职责边界
 *
 * - **录制期间永不丢点**：本类只追加，不覆盖。超预算的处理全在出栈时（[build]）。
 * - **按指分组**：每根手指一条内部 [Track]，各自保形、各自维护噪声门限与停顿。
 * - **统一时间轴**：全手势共用一条轴，`t = 0` 是第一根手指 DOWN 的那一刻。
 *
 * ## 时间轴：共享虚拟时钟
 *
 * 实现上不是直接用 `eventTime - gestureDownEventTime`（DESIGN.md §C.3 的字面写法），
 * 而是维护一个**共享虚拟时钟** `clock`：每来一个时间片，让 `clock` 前进
 * `clamp(dt, 1, 500)` 毫秒（`1..500` 正是旧版 `MIN_STEP_MILLS`/`MAX_STEP_MILLS`
 * 的钳制），各指的采样点直接挂在 `clock` 上。
 *
 * 绕这一圈有两个理由：
 *
 * 1. **单指必须与 1.6.9.24 等价**（硬约束 3）。旧版的时间轴就是「各段钳制后的
 *    duration 之和」—— 真实时间差一旦超过 500ms 会被截断。虚拟时钟复刻的正是
 *    这套语义，于是单指录制的旧格式 serial 能与旧版逐字节相同。
 * 2. **多指必须共用一条轴**（§C.3 的定稿意图）。所有采样点的 `t` 都取全局 `clock`，
 *    所以「手指错开按下」能被如实表达（`downTime` 之差 = 真实按下间隔），
 *    回放端才能把 `t` 映射成 `StrokeDescription(startTime = t_down, ...)`。
 *
 * ### 为什么不能「每指各自累加自己的游标」
 *
 * 那样每一根手指都会把**全局流逝的时间**算成自己的，导致：
 * 后按下的手指一旦开始移动，它的时间轴会「追上」先按下的手指，两者不再可比 ——
 * 而多指手势的全部意义就是**同时性**。所以采样点的 `t` 必须取全局时钟。
 *
 * ## 与 1.6.9.24 的差异（只有一处，且是刻意的）
 *
 * 旧版超 `MAX_POINTS=120` 个 move 时会**覆盖上一个点**（`lastMove.x = x`），
 * 把 L 形手势毁成 71.6px 偏差、整圈毁成 508.0px 偏差。
 * 本类**没有这个分支**：覆盖被 [build] 出栈时的 RDP 取代。
 *
 * 除这一处之外，单指路径与 1.6.9.24 **逐字节等价**（含噪声门限、停顿合并、
 * 抬手不加点这些反直觉的细节 —— 详见 REPORT.md「单指零回归」一节的逐条对照）。
 *
 * ## ⚠️ 「抬手不加点」与「抬手时间」是两件事
 *
 * 1.6.9.24 的抬手点**不进采样点序列**（`recordRelease` 是死代码，见 [onUp]），
 * 这一点必须照抄，否则单指就不是零回归。
 *
 * 但**抬手时刻本身**必须进时间轴 —— 否则多指的「区间重叠」判定会失效：
 * 「前指已抬起、后指才按下」（接力）要判成**非**多指，「两指同时在场」要判成
 * 多指，这都要求 `upTime` 落在同一条时间轴上。因此 [onUp] 在 flush 停顿之后
 * **推进时钟**再记 `upTime`。
 *
 * 代价：单指手势的 `upTime` 比旧版的「末点 t」大了「抬手那一段的时长」。
 * 这不影响旧格式 serial（它只由采样点序列构成），也不影响回调里的 `duration`
 * （见 [legacyDuration]）。
 */
class GestureCaptureSession(
    /** 噪声门限：与本指上一个已记录点的距离小于它就只累计停顿，不产出移动点。 */
    private val minDistancePx: Float = DEFAULT_MIN_DISTANCE_PX,
    /** 停顿达到这个长度就单独产出一个停顿点（旧版 `STILL_ENTER_MILLS`）。 */
    private val stillEnterMillis: Long = DEFAULT_STILL_ENTER_MILLS,
    /** 单段时长的下界（旧版 `MIN_STEP_MILLS`）。 */
    private val minStepMillis: Long = 1L,
    /** 单段时长的上界（旧版 `MAX_STEP_MILLS`）。 */
    private val maxStepMillis: Long = 500L,
    /** 原始点总数硬上限（内存兜底，DESIGN.md §A.3）。 */
    private val rawMaxTotalPoints: Int = RAW_MAX_TOTAL_POINTS,
    /** 降采样后的总点数上限（DESIGN.md §A.3）。 */
    private val maxTotalPoints: Int = MAX_TOTAL_POINTS,
) {

    companion object {
        /** 旧版 `GestureRecorder.MIN_DISTANCE_PX = 3f`。 */
        const val DEFAULT_MIN_DISTANCE_PX = 3.0f

        /** 旧版 `GestureRecorder.STILL_ENTER_MILLS = 40L`。 */
        const val DEFAULT_STILL_ENTER_MILLS = 40L
    }

    /**
     * 一根手指的采集状态。
     *
     * @param downClock 该指按下时共享时钟的值（= 它在统一时间轴上的 downTime）
     */
    private class Track(
        val pointerId: Int,
        val downClock: Long,
    ) {
        /** 抬起时刻；未抬起为 null。 */
        var upTime: Long? = null

        /** 本指上一个**已记录**点的坐标（噪声门限的比较基准）。 */
        var lastRecordedX: Int = 0
        var lastRecordedY: Int = 0

        /** 本指上一个已记录采样点的 t。 */
        var lastRecordedT: Long = downClock

        /** 累计中的停顿时长（还没达到 [stillEnterMillis] 的那些）。 */
        var holding: Long = 0L

        val samples: ArrayList<CapturedSample> = ArrayList()
    }

    /** 共享虚拟时钟（统一时间轴，采样点与指针生命周期共用）。 */
    private var clock: Long = 0L

    /** 上一次处理过的时间片时间戳（真实时间，用于算 dt）。 */
    private var lastEventTime: Long = 0L

    /** 手势是否已经开始（第一根手指按下）。 */
    var isRecording: Boolean = false
        private set

    /** 手势是否已经结束（最后一根手指抬起，或被取消）。 */
    var isFinished: Boolean = false
        private set

    /** 按 pointerId 索引的手指（`LinkedHashMap` 保留插入顺序 = 按下顺序）。 */
    private val tracks = LinkedHashMap<Int, Track>()

    /** 原始点总数（进 [GestureSimplifier] 之前）。 */
    private var rawPointCount = 0

    /** 因为触到 [rawMaxTotalPoints] 而被丢弃的点数（内存兜底计数）。 */
    var droppedRawPoints: Int = 0
        private set

    /** 是否已经出现过第二根手指（多指下要禁用长按检测，DESIGN.md §C.4 决策 D3）。 */
    var sawMultiplePointers: Boolean = false
        private set

    /**
     * 第一根按下的手指的 pointerId。
     *
     * 旧版录制器只跟 `pointerIndex 0`（等价于「第一根按下的手指」），所以
     * 多指手势降级成旧格式时用它当「主指」。
     */
    var primaryPointerId: Int? = null
        private set

    /**
     * 喂一个触摸观测。
     */
    fun onObservation(observation: TouchObservation) {
        if (isFinished) return
        when (observation.action) {
            TouchAction.DOWN, TouchAction.POINTER_DOWN -> onDown(observation)
            TouchAction.MOVE -> onMove(observation)
            TouchAction.POINTER_UP, TouchAction.UP -> onUp(observation)
            TouchAction.CANCEL -> cancel()
        }
    }

    /**
     * 一根手指按下。
     */
    private fun onDown(observation: TouchObservation) {
        val batch = observation.batches.lastOrNull() ?: return
        val point = batch.points.firstOrNull() ?: return
        if (!isRecording) {
            // 手势起点：clock 从 0 开始，第一根手指的 downTime = 0。
            isRecording = true
            clock = 0L
            lastEventTime = batch.t
        } else {
            // 后来的手指：它按下之前的时间已经消耗掉了，共享时钟必须前进。
            advanceClock(batch.t)
        }
        if (tracks.containsKey(point.pointerId)) return
        if (tracks.isEmpty()) {
            primaryPointerId = point.pointerId
        } else {
            sawMultiplePointers = true
        }
        val track = Track(point.pointerId, clock)
        track.lastRecordedX = point.x
        track.lastRecordedY = point.y
        track.lastRecordedT = clock
        track.samples.add(CapturedSample(point.x, point.y, clock, isPause = false))
        rawPointCount++
        tracks[point.pointerId] = track
    }

    /**
     * 移动：逐**时间片**处理（一个 MOVE 事件带 `historySize + 1` 个时间片）。
     *
     * ⚠️ 关键：**时间轴按时间片推进，不按手指推进**。
     * 同一个时间片里的所有手指共享同一个 `t`（`MotionEvent` 语义保证），
     * 如果按手指推进时钟，多指场景下时间轴会被放大 N 倍。
     */
    private fun onMove(observation: TouchObservation) {
        if (!isRecording) return
        for (batch in observation.batches) {
            val delta = advanceClock(batch.t)
            for (point in batch.points) {
                val track = tracks[point.pointerId] ?: continue
                val distance = hypot(
                    (point.x - track.lastRecordedX).toFloat(),
                    (point.y - track.lastRecordedY).toFloat(),
                )
                if (distance < minDistancePx) {
                    // 太近：不算一个移动点，只累计停顿。**时间不丢**。
                    track.holding += delta
                    continue
                }
                commitMove(track, point.x, point.y, delta)
            }
        }
    }

    /**
     * 一根手指抬起。
     *
     * ## 与 1.6.9.24 的一致性（本节每个「刻意」都是对照过的）
     *
     * 旧版 `onTouchUp()` 的顺序是：
     *
     * ```
     * isPaused = true
     * ...
     * recordRelease(event.rawX, event.rawY, event.eventTime)   // ← 见下
     * flushHolding()
     * ```
     *
     * 而 `recordRelease()` 的第一行是 `if (isPaused) return` —— **`isPaused` 已经被
     * 置成 true 了，所以 `recordRelease` 是死代码**（实测确认，见 REPORT.md
     * 「发现 1」）。也就是说 1.6.9.24 的实际行为是：
     *
     * - 抬手点**不**被记录（既不进 `samples`，也不进 `holdingDuration`）；
     * - 抬手事件与最后一次 MOVE 之间的真实时间差**被丢弃**；
     * - `flushHolding()` 只 flush 此前由噪声门限累计出来的停顿。
     *
     * 本实现**照抄这个行为**（否则单指就不是零回归了）。代价是「手指按住不动
     * 然后抬手」的那段静止时间不进手势时长 —— 这是 1.6.9.24 的既有行为，
     * 修它属于行为变更，留给 lead 决策（REPORT.md「遗留 / 未做」第 1 条）。
     *
     * 多指时，`ACTION_POINTER_UP` 也照此处理：抬起的那根手指的轨迹到此为止，
     * 其它手指继续，时间轴不受影响。
     *
     * ### ⚠️ 但时钟**要**推进
     *
     * 与「抬手不加点」相反，**抬手时刻本身必须进时间轴**（见类注释）。
     * 顺序是：先 flush 停顿（用 `lastRecordedT + pending`，不依赖时钟），
     * 再推进时钟，最后记 `upTime = clock`。
     */
    private fun onUp(observation: TouchObservation) {
        val batch = observation.batches.lastOrNull() ?: return
        val point = batch.points.firstOrNull() ?: return
        val track = tracks[point.pointerId] ?: return
        // ⚠️ 刻意**不**记录抬手点：与 1.6.9.24 的「抬手不加点」保持一致。
        flushHolding(track)
        // 抬手时刻要进时间轴（多指的区间重叠判定靠它）。
        advanceClock(batch.t)
        track.upTime = clock
        if (observation.action == TouchAction.UP || tracks.values.all { it.upTime != null }) {
            isFinished = true
        }
    }

    /** 手势被取消。 */
    fun cancel() {
        isFinished = true
    }

    /**
     * 出栈：产出**未降采样**的原始手势。
     */
    fun buildRaw(): CapturedGesture {
        val pointers = tracks.values.map { track ->
            CapturedPointer(
                pointerId = track.pointerId,
                downTime = track.downClock,
                upTime = track.upTime,
                samples = track.samples.toList(),
            )
        }
        return CapturedGesture(pointers.sortedWith(compareBy({ it.downTime }, { it.pointerId })))
    }

    /**
     * 出栈：产出**已降采样**的手势（DESIGN.md §C.4 的定稿流程）。
     *
     * 降采样只发生在这一步：录制期间一个点都不覆盖、不丢。
     */
    fun build(): CapturedGesture {
        return GestureSimplifier.simplify(buildRaw(), maxTotalPoints)
    }

    /**
     * 旧版语义的「手势时长」：所有采样点的 `t` 的最大值。
     *
     * 等价于 1.6.9.24 的 `gestureDuration`（各项 duration 之和），
     * **不**包含抬手那一段（旧版把抬手时间差丢了）。
     */
    val legacyDuration: Long
        get() = tracks.values.maxOfOrNull { track ->
            track.samples.maxOfOrNull { it.t } ?: 0L
        } ?: 0L

    // ------------------------------------------------------------------ 内部

    /**
     * 推进时钟，返回前进量。
     *
     * 前进量 = `clamp(eventTime - lastEventTime, minStep, maxStep)`，
     * 与旧版 `record()` 里的 `coerceIn(MIN_STEP_MILLS, MAX_STEP_MILLS)` 同源。
     */
    private fun advanceClock(eventTime: Long): Long {
        val dt = (eventTime - lastEventTime).coerceIn(minStepMillis, maxStepMillis)
        lastEventTime = eventTime
        clock += dt
        return dt
    }

    /**
     * 提交一个移动点。
     *
     * 与旧版 `commitMove` 一致：还没到 [stillEnterMillis] 的停顿并进这一段的时长；
     * 到了就单独 flush 成一个停顿点。
     */
    private fun commitMove(track: Track, x: Int, y: Int, duration: Long) {
        var total = duration
        if (track.holding in 1 until stillEnterMillis) {
            total += track.holding
            track.holding = 0L
        } else if (track.holding > 0L) {
            flushHolding(track)
        }
        appendSample(track, x, y, clock, isPause = false)
    }

    /**
     * 把累计中的停顿产成一个停顿点（坐标 = 本指上一个已记录点）。
     *
     * 停顿点的结束时刻 = `lastRecordedT + holding`：
     * - 在 `commitMove` 里 flush（停顿来自**之前**的时间片）→ 结束于本时间片开始前；
     * - 在抬手时 flush（停顿含本时间片）→ 结束于当前时钟。
     * 两种情况统一用「上一个采样点的 t + 累计停顿」表达，天然自洽。
     */
    private fun flushHolding(track: Track) {
        val pending = track.holding
        if (pending <= 0L) return
        track.holding = 0L
        appendSample(
            track,
            track.lastRecordedX,
            track.lastRecordedY,
            track.lastRecordedT + pending,
            isPause = true,
        )
    }

    /**
     * 产出一个采样点。
     *
     * ⚠️ 这里是「永不丢点」的落点：**没有覆盖分支**。旧版超限时会把上一个点改掉
     * （`lastMove.x = x`），那正是 §C.4 要修的形状毁坏 bug。
     */
    private fun appendSample(
        track: Track,
        x: Int,
        y: Int,
        t: Long,
        isPause: Boolean,
    ) {
        if (rawPointCount >= rawMaxTotalPoints) {
            // 内存兜底：丢弃**后来的**原始点（不是覆盖已记录的）。
            // 8192 点 ≈ 单指 43 秒 / 4 指 11 秒的连续拖动，正常手势到不了这里。
            droppedRawPoints++
            return
        }
        track.samples.add(CapturedSample(x, y, t, isPause))
        track.lastRecordedX = x
        track.lastRecordedY = y
        track.lastRecordedT = t
        rawPointCount++
    }
}

/** 两点之间的欧氏距离。 */
private fun hypot(dx: Float, dy: Float): Float = kotlin.math.hypot(dx, dy)
