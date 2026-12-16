/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 回放计划里的一个点（`android.graphics.Point` 的纯 Kotlin 替身）。
 */
data class ReplayPoint(val x: Int, val y: Int)

/**
 * 一条手指在某一批派发里的一条 stroke。
 *
 * @property startTime 相对本批派发起点的延迟（同一批里各 stroke 可以不同 → 「错开按下」）
 * @property duration 这条 stroke 自己的时长（> 0）
 * @property points 至少两个点；保证不全相同（零长路径会被补 1px，见
 *   [MultiTouchReplayPlanner.ensureNonDegenerate]）
 * @property holdsOnly 这一段只是「原地按住」（手指已抬起，为了让 continueStroke
 *   链保持全员参与而补的空转段）
 */
data class StrokePlan(
    val pointerId: Int,
    val startTime: Long,
    val duration: Long,
    val points: List<ReplayPoint>,
    val holdsOnly: Boolean = false,
)

/**
 * 一次 `dispatchGesture`（无障碍）或一次 `performGesture`（Shizuku）要送出去的东西。
 *
 * @property continuesPrevious 这些 stroke 必须是上一批的 `continueStroke` 结果
 *   （无障碍通道专用；DESIGN.md §0.1 的「全有或全无」约束）
 */
data class DispatchPlan(
    val strokes: List<StrokePlan>,
    val continuesPrevious: Boolean,
)

/**
 * 一条 [MultiTouchGesture] 的完整回放计划。
 */
data class MultiTouchReplayPlan(
    val dispatches: List<DispatchPlan>,
    val totalDuration: Long,
    val mode: Mode,
) {

    enum class Mode {

        /**
         * 一次派发，所有 stroke 的 `startTime`/`duration` 都是录制时的真值 →
         * **零语义损失**。适用：所有手指**同时抬起**（含错开按下）。
         */
        SingleDispatch,

        /**
         * 多次派发 + `continueStroke` 链。早抬起的手指在抬起之后**原地按住**直到手势
         * 结束 → 抬指时刻被延后（DESIGN.md §D.2 的 `DegradedExtendedTails`）。
         */
        ChainedWithHolds,
    }
}

/**
 * [MultiTouchGesture] → [MultiTouchReplayPlan]。
 *
 * 纯 Kotlin（无 `android.*`），因为计划对不对是**语义**问题，可以离线断言；
 * 只有「把计划翻成 `StrokeDescription` / `PointerGesture`」那一步才需要 Android。
 *
 * ## 为什么「错开按下」不需要链，「错开抬起」需要
 *
 * 一次 `GestureDescription` 里每条 stroke 都有自己的 `startTime`，所以「A 在 0ms
 * 按下、B 在 50ms 按下」原样写成 `startTime=0/50` 就够。
 *
 * 而「A 在 300ms 抬起、B 到 320ms 才抬起」如果一次派发，就依赖平台在 A 的 stroke
 * 结束后替它发 `ACTION_POINTER_UP`。这一点**没有文档保证**（DESIGN.md §H 的 R1）。
 * 本实现不赌它：错开抬起时走 §D.2 定稿的保守方案 —— 链式派发，早抬起的手指补
 * 「原地按住」段。
 *
 * ## 为什么「原地按住」只能靠链式实现（纯几何事实，不需要真机验证）
 *
 * 单次派发里一条 stroke 只有一个 `Path` 和一个 `duration`，`MotionEventInjector`
 * 按**路径弧长**分摊时间。把同一个点再 `lineTo` 一次弧长不变 → 手指只会走得更慢，
 * **不会停住**。所以「路径末尾补一个相同坐标点」表达不了末尾停顿。
 *
 * 而链式派发的每一段是独立 stroke，各有自己的 `Path` 与 `duration`，于是「这一段
 * 不动、持续 20ms」可以写成「一段 1px 微量位移 + 20ms」：时间严格正确，只有位移有
 * 1px 抖动（与原 `StrokeSegment.buildPath()` 对停顿的处理完全相同）。
 */
object MultiTouchReplayPlanner {

    /** `StrokeDescription` 不接受 `duration <= 0`（会抛 `IllegalArgumentException`）。 */
    const val MIN_STROKE_DURATION_MILLIS = 1L

    /** 零长路径补的像素数，与原 `GestureGenerator` 的实现一致（1px）。 */
    const val NON_DEGENERATE_NUDGE_PX = 1

    fun plan(gesture: MultiTouchGesture, allowChaining: Boolean = true): MultiTouchReplayPlan {
        val pointers = gesture.pointers.filter { it.samples.isNotEmpty() }
        if (pointers.isEmpty()) {
            return MultiTouchReplayPlan(emptyList(), 0, MultiTouchReplayPlan.Mode.SingleDispatch)
        }
        val totalDuration = totalDurationOf(pointers)
        if (totalDuration <= 0L) {
            // 所有手指的时长都是 0（理论上录制侧不会产出）：给一个最短的合法时长，
            // 让「两指轻点」这种情况仍然能派发而不是抛异常。
            val tap = pointers.map { tapStroke(it) }
            return MultiTouchReplayPlan(
                listOf(DispatchPlan(tap, continuesPrevious = false)),
                MIN_STROKE_DURATION_MILLIS,
                MultiTouchReplayPlan.Mode.SingleDispatch,
            )
        }
        if (hasSimultaneousRelease(pointers, totalDuration) || !allowChaining) {
            return MultiTouchReplayPlan(
                dispatches = listOf(
                    DispatchPlan(
                        strokes = pointers.map { singleDispatchStroke(it, totalDuration) },
                        continuesPrevious = false,
                    )
                ),
                totalDuration = totalDuration,
                mode = MultiTouchReplayPlan.Mode.SingleDispatch,
            )
        }
        return MultiTouchReplayPlan(
            dispatches = chainedDispatches(pointers, totalDuration),
            totalDuration = totalDuration,
            mode = MultiTouchReplayPlan.Mode.ChainedWithHolds,
        )
    }

    /**
     * 所有手指是否在 [totalDuration] **同时**结束（未抬起的手指视为在总时长结束）。
     *
     * 这是「能不能一次派发如实还原」的唯一判据。
     */
    fun hasSimultaneousRelease(pointers: List<PointerTrack>, totalDuration: Long): Boolean {
        if (pointers.size <= 1) return true
        return pointers.all { relativeEnd(it) == totalDuration }
    }

    /** 手势总时长：所有手指结束时刻的最大值。 */
    fun totalDurationOf(pointers: List<PointerTrack>): Long =
        pointers.maxOfOrNull { relativeEnd(it) } ?: 0L

    private fun relativeEnd(track: PointerTrack): Long =
        track.upTime ?: track.samples.lastOrNull()?.t ?: track.downTime

    /**
     * 单次派发里一根手指的 stroke。
     *
     * `startTime` 用录制时的 `downTime`（「错开按下」靠它如实表达），`duration` 是本指
     * 从按下到 [totalDuration] 的长度 —— 于是**每条 stroke 都在同一时刻结束**，
     * 不依赖平台的补齐行为。
     */
    private fun singleDispatchStroke(track: PointerTrack, totalDuration: Long): StrokePlan {
        val start = track.downTime.coerceIn(0L, totalDuration)
        val duration = (totalDuration - start).coerceAtLeast(MIN_STROKE_DURATION_MILLIS)
        return StrokePlan(
            pointerId = track.pointerId,
            startTime = start,
            duration = duration,
            points = ensureNonDegenerate(track.samples.map { ReplayPoint(it.x, it.y) }),
        )
    }

    /** 总时长为 0 的极端情况：每根手指一条最短的零长（补 1px）stroke。 */
    private fun tapStroke(track: PointerTrack): StrokePlan = StrokePlan(
        pointerId = track.pointerId,
        startTime = 0,
        duration = MIN_STROKE_DURATION_MILLIS,
        points = ensureNonDegenerate(track.samples.map { ReplayPoint(it.x, it.y) }),
    )

    /**
     * 链式派发：按「在场手指集合不变」切段，每段一次派发，**每根手指每段都有 stroke**
     * （已抬起的手指补「原地按住」段），于是 §0.1 的「全有或全无」恒成立。
     */
    private fun chainedDispatches(
        pointers: List<PointerTrack>,
        totalDuration: Long,
    ): List<DispatchPlan> {
        val boundaries = sortedSetOf(0L, totalDuration)
        pointers.forEach {
            boundaries.add(it.downTime.coerceIn(0L, totalDuration))
            it.upTime?.let { up -> boundaries.add(up.coerceIn(0L, totalDuration)) }
        }
        val times = boundaries.filter { it in 0..totalDuration }.toList()
        val dispatches = ArrayList<DispatchPlan>(times.size)
        for (i in 0 until times.lastIndex) {
            val segStart = times[i]
            val segEnd = times[i + 1]
            if (segEnd <= segStart) continue
            val strokes = pointers.mapNotNull { segmentPiece(it, segStart, segEnd) }
            if (strokes.isEmpty()) continue
            dispatches.add(
                DispatchPlan(strokes = strokes, continuesPrevious = dispatches.isNotEmpty())
            )
        }
        return dispatches
    }

    /**
     * 一根手指在 `[segStart, segEnd)` 这一段的 stroke：边界位置按采样点线性插值
     * （保证段与段首尾相接、不跳），中间用真采样点。
     */
    private fun segmentPiece(track: PointerTrack, segStart: Long, segEnd: Long): StrokePlan? {
        if (segEnd <= segStart) return null
        val startPos = positionAt(track, segStart) ?: return null
        val endPos = positionAt(track, segEnd) ?: startPos
        val inner = track.samples.filter { it.t > segStart && it.t < segEnd }
            .map { ReplayPoint(it.x, it.y) }
        val raw = ArrayList<ReplayPoint>(inner.size + 2)
        raw.add(startPos)
        raw.addAll(inner)
        raw.add(endPos)
        val holdsOnly = startPos == endPos && inner.all { it == startPos }
        return StrokePlan(
            pointerId = track.pointerId,
            startTime = 0,
            duration = segEnd - segStart,
            points = ensureNonDegenerate(raw),
            holdsOnly = holdsOnly,
        )
    }

    /** 采样点上的线性插值（`t` 落在首尾之外时贴边）。 */
    fun positionAt(track: PointerTrack, t: Long): ReplayPoint? {
        val samples = track.samples
        if (samples.isEmpty()) return null
        if (t <= samples.first().t) return ReplayPoint(samples.first().x, samples.first().y)
        if (t >= samples.last().t) return ReplayPoint(samples.last().x, samples.last().y)
        for (i in 1 until samples.size) {
            val previous = samples[i - 1]
            val current = samples[i]
            if (t > current.t) continue
            val span = current.t - previous.t
            if (span <= 0L) return ReplayPoint(current.x, current.y)
            val fraction = (t - previous.t).toDouble() / span.toDouble()
            return ReplayPoint(
                previous.x + Math.round(fraction * (current.x - previous.x)).toInt(),
                previous.y + Math.round(fraction * (current.y - previous.y)).toInt(),
            )
        }
        return ReplayPoint(samples.last().x, samples.last().y)
    }

    /**
     * 一条 stroke 的 `Path` **不能是零长度**（`StrokeDescription` 会抛
     * `IllegalArgumentException`，见原 `GestureGenerator.kt:142-146` 的处理）。
     *
     * 零长路径补 1px：`(x, y) -> (x + 1, y)`。这是既有代码就有的做法，双指轻点
     * （两根零长路径）因此能正常派发（DESIGN.md §D.1「零长路径必须补 1px」）。
     */
    fun ensureNonDegenerate(points: List<ReplayPoint>): List<ReplayPoint> {
        if (points.isEmpty()) return points
        val first = points.first()
        if (points.size >= 2 && points.any { it != first }) return points
        return listOf(first, ReplayPoint(first.x + NON_DEGENERATE_NUDGE_PX, first.y))
    }

    /**
     * Shizuku / root 通道要的「一根手指 = 一串带时长的动作」。
     *
     * 与无障碍通道不同，这条通道**不需要**补齐/分段：注入的是 `MotionEvent` 序列，
     * `ACTION_POINTER_DOWN/UP` 的索引由自己排（§D.4），所以错开按下与错开抬起都能
     * 如实表达 → 这条通道上永远是 `Full`。
     */
    fun pointerGestureSpecs(gesture: MultiTouchGesture): List<PointerGestureSpec> =
        gesture.pointers.mapNotNull { track ->
            val samples = track.samples
            if (samples.isEmpty()) return@mapNotNull null
            val actions = ArrayList<PlannedAction>(samples.size)
            var previousT = samples.first().t
            for (i in 1 until samples.size) {
                val current = samples[i]
                actions.add(
                    PlannedAction(
                        x = current.x,
                        y = current.y,
                        duration = (current.t - previousT).coerceAtLeast(0L),
                    )
                )
                previousT = current.t
            }
            PointerGestureSpec(
                pointerId = track.pointerId,
                downTime = track.downTime.coerceAtLeast(0L),
                startX = samples.first().x,
                startY = samples.first().y,
                actions = actions,
            )
        }
}

/** Shizuku 通道的一根手指：先等 `downTime`，再依次走 [actions]。 */
data class PointerGestureSpec(
    val pointerId: Int,
    val downTime: Long,
    val startX: Int,
    val startY: Int,
    val actions: List<PlannedAction>,
) {
    /** 这根手指 `PointerGesture` 的总时长（= 各动作时长之和）。 */
    val totalActionDuration: Long get() = actions.sumOf { it.duration }

    /** 结束时刻（统一时间轴）。 */
    val endTime: Long get() = downTime + totalActionDuration
}

/** 一次带时长的移动（`PointerGesture.moveWithDuration` 的纯数据形态）。 */
data class PlannedAction(val x: Int, val y: Int, val duration: Long)
