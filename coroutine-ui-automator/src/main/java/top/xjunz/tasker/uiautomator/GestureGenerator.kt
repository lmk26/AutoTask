/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.uiautomator

import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.annotation.RequiresApi
import androidx.test.uiautomator.PointerGesture
import top.xjunz.shared.utils.unsupportedOperation
import top.xjunz.tasker.task.gesture.multitouch.DispatchPlan
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchReplayPlanner
import top.xjunz.tasker.task.gesture.multitouch.ReplayPoint

/**
 * @author xjunz 2021/9/19
 */
object GestureGenerator {

    private const val MOTION_EVENT_INJECTION_DELAY_MILLIS: Long = 5

    private fun makePath(first: Point, vararg rest: Point): Path {
        val path = Path()
        path.moveTo(first.x.toFloat(), first.y.toFloat())
        for (point in rest) {
            path.lineTo(point.x.toFloat(), point.y.toFloat())
        }
        return path
    }

    private fun makePath(points: Array<out Point>): Path {
        val path = Path()
        points.forEachIndexed { i, v ->
            if (i == 0) {
                path.moveTo(v.x.toFloat(), v.y.toFloat())
            } else {
                path.lineTo(v.x.toFloat(), v.y.toFloat())
            }
        }
        return path
    }

    private fun makeStandaloneStroke(path: Path, duration: Long): StrokeDescription {
        return StrokeDescription(path, 0, duration)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun makeContinuableStroke(path: Path, duration: Long): StrokeDescription {
        return StrokeDescription(path, 0, duration, true)
    }

    private fun makeGesture(strokes: Iterable<StrokeDescription>): GestureDescription {
        return GestureDescription.Builder().apply {
            for (stroke in strokes) {
                addStroke(stroke)
            }
        }.build()
    }

    private fun makeGesture(vararg strokes: StrokeDescription): GestureDescription {
        return GestureDescription.Builder().apply {
            for (stroke in strokes) {
                addStroke(stroke)
            }
        }.build()
    }

    private fun makeTapGesture(x: Int, y: Int, timeout: Long) =
        makeGesture(makeStandaloneStroke(makePath(Point(x, y)), timeout))

    fun makeClickGesture(x: Int, y: Int) =
        makeTapGesture(x, y, ViewConfiguration.getTapTimeout().toLong())

    fun makeLongClickGesture(x: Int, y: Int) =
        makeTapGesture(x, y, ViewConfiguration.getLongPressTimeout().toLong())

    fun makeSwipeGesture(downX: Int, downY: Int, upX: Int, upY: Int, steps: Int, drag: Boolean) =
        if (drag) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val f = makeContinuableStroke(
                    makePath(Point(downX, downY)),
                    ViewConfiguration.getLongPressTimeout().toLong()
                )
                val s = f.continueStroke(
                    makePath(Point(downX, downY), Point(upX, upY)), 0,
                    MOTION_EVENT_INJECTION_DELAY_MILLIS * steps, true
                )
                val t = s.continueStroke(
                    makePath(Point(downX, downY)),
                    0,
                    ViewConfiguration.getTapTimeout().toLong(),
                    false
                )
                makeGesture(f, s, t)
            } else {
                unsupportedOperation("Drag & swipe is not supported under API 26")
            }
        } else {
            makeGesture(
                makeStandaloneStroke(
                    makePath(Point(downX, downY), Point(upX, upY)),
                    steps * MOTION_EVENT_INJECTION_DELAY_MILLIS
                )
            )
        }

    fun makeSwipeGesture(segments: Array<out Point>?, segmentSteps: Int): GestureDescription {
        check(segments != null && segments.isNotEmpty())
        return makeGesture(
            makeStandaloneStroke(
                makePath(segments),
                segments.size * segmentSteps * MOTION_EVENT_INJECTION_DELAY_MILLIS
            )
        )
    }

    /**
     * A run of consecutive actions that share one stroke: either a travel (one or more moves
     * folded into a single path) or a still period (a pause).
     */
    private class StrokeSegment(
        val points: MutableList<Point>,
        var duration: Long,
        val isPause: Boolean,
    ) {

        fun buildPath(): Path {
            val first = points.first()
            val path = Path()
            path.moveTo(first.x.toFloat(), first.y.toFloat())
            var hasSegment = false
            for (i in 1 until points.size) {
                val point = points[i]
                val previous = points[i - 1]
                if (point.x == previous.x && point.y == previous.y) continue
                path.lineTo(point.x.toFloat(), point.y.toFloat())
                hasSegment = true
            }
            if (!hasSegment) {
                // A stroke must have a non-zero length. A still period is replayed as an
                // imperceptible 1px step, which is what this code path always did.
                path.lineTo(first.x + 1F, first.y.toFloat())
            }
            return path
        }
    }

    /** Upper bound of strokes per gesture; keeps the serial dispatch cost bounded. */
    private const val MAX_STROKES = 8

    /**
     * Groups the actions of this gesture into as few strokes as possible.
     *
     * Consecutive moves are folded into one path (their durations are summed), while a pause
     * always starts a new segment: a pause means "the finger stays put", and folding it into the
     * surrounding path would replay travel during the hold instead of a standstill.
     */
    private fun PointerGesture.buildStrokeSegments(): List<StrokeSegment> {
        val segments = ArrayList<StrokeSegment>()
        for (action in actions) {
            val last = segments.lastOrNull()
            // `PointerGesture.pause()` appends a PointerPauseAction whose start and end are the
            // very same Point instance (and whose interpolate() is constant). Both action classes
            // are private, so reference identity of start/end is the only stable discriminator.
            val isPause = action.start === action.end
            if (action.duration == 0L) {
                // Not replayed, but its end point still belongs to the path so that the geometry
                // stays continuous across it.
                if (last != null && !last.isPause) {
                    last.points.add(action.end)
                }
                continue
            }
            if (isPause) {
                if (last != null && last.isPause) {
                    last.duration += action.duration
                } else {
                    segments.add(StrokeSegment(mutableListOf(action.end), action.duration, true))
                }
            } else if (last != null && !last.isPause) {
                last.points.add(action.end)
                last.duration += action.duration
            } else {
                segments.add(
                    StrokeSegment(
                        mutableListOf(action.start, action.end), action.duration, false
                    )
                )
            }
        }
        // Pathological recordings with many still periods could exceed the budget. Folding a
        // pause into a neighbour keeps the total duration exact, it only smooths the standstill.
        while (segments.size > MAX_STROKES) {
            var index = -1
            var shortest = Long.MAX_VALUE
            for (i in segments.indices) {
                val segment = segments[i]
                if (!segment.isPause) continue
                if (segment.duration < shortest) {
                    shortest = segment.duration
                    index = i
                }
            }
            if (index < 0) break
            val pause = segments.removeAt(index)
            val neighbour = segments.getOrNull(index) ?: segments.getOrNull(index - 1) ?: break
            neighbour.duration += pause.duration
        }
        return segments
    }

    /**
     * Convert [PointerGesture]s to a [GestureDescription] for the accessibility service to perform.
     *
     * The returned list holds **one stroke per logical segment**, each one created exactly once.
     * A gesture without pauses therefore yields a single stroke no matter how many points were
     * recorded, instead of one stroke per point: [A11yGestureController] dispatches them serially
     * and waits for `onCompleted` in between, so the old one-stroke-per-point shape cost one
     * accessibility round-trip (and one dead stop) per recorded point.
     */
    fun PointerGesture.convertToStrokes(): List<StrokeDescription> {
        val segments = buildStrokeSegments()
        if (segments.isEmpty()) {
            // Every action had a zero duration. Return a tap rather than an empty list, which the
            // caller would index blindly.
            return listOf(
                makeStandaloneStroke(
                    makePath(start()), ViewConfiguration.getTapTimeout().toLong()
                )
            )
        }
        if (segments.size > 1 && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Only a chain of continuable strokes can express a gesture with standstills. This
            // was already unsupported; a single unbroken travel now works even here, because it
            // is emitted as one standalone stroke.
            unsupportedOperation("Continuable stroke is not supported under Android O")
        }
        val strokes = ArrayList<StrokeDescription>(segments.size)
        var previous: StrokeDescription? = null
        segments.forEachIndexed { index, segment ->
            val path = segment.buildPath()
            val hasNext = index < segments.lastIndex
            val stroke = if (previous == null) {
                if (hasNext) {
                    StrokeDescription(path, 0, segment.duration, true)
                } else {
                    StrokeDescription(path, 0, segment.duration)
                }
            } else {
                previous!!.continueStroke(path, 0, segment.duration, hasNext)
            }
            strokes.add(stroke)
            previous = stroke
        }
        return strokes
    }

    // ------------------------------------------------------------------ 多指（阶段 3）

    /**
     * 一条手指在回放计划里的点 → `Path`。
     *
     * 相邻重复点被跳过（`lineTo` 同一个点不增加弧长，只会让 MotionEventInjector 把
     * 已有弧长摊得更慢 —— 那是**形状失真**，不是「停顿」）。
     */
    private fun List<ReplayPoint>.toPath(): Path {
        val path = Path()
        val first = first()
        path.moveTo(first.x.toFloat(), first.y.toFloat())
        for (i in 1 until size) {
            val point = this[i]
            val previous = this[i - 1]
            if (point == previous) continue
            path.lineTo(point.x.toFloat(), point.y.toFloat())
        }
        return path
    }

    /**
     * [MultiTouchGesture] → **每一批 `dispatchGesture` 要的全部 stroke**（无障碍通道）。
     *
     * 这是 DESIGN.md §D.3 定稿的「`MultiTouchGesture.convertToStrokeGroup()`」：
     * 一条手指 = 一条 stroke，全部放进**同一个** `GestureDescription`（否则就不是同时
     * 按下）。`startTime` 取该指录制时的 `downTime` —— 这就是「错开按下」能如实表达
     * 的原因。
     *
     * 返回值可能**多于一批**（错开抬起时走 §D.2 的链式补齐，每批一次派发）；
     * 批与批之间必须用 `continueStroke` 串起来，见 [continueStrokeBatch]。
     *
     * @param allowChaining 见 [MultiTouchReplayPlanner.plan]。传 `false` 时只会返回
     *   一批（错开抬起的手势会被压成「同时抬起」的语义，调用方应先用
     *   [MultiTouchCapability.canReplay] 判掉）
     */
    fun MultiTouchGesture.convertToStrokeGroup(
        allowChaining: Boolean = true,
    ): List<List<StrokeDescription>> {
        val plan = MultiTouchReplayPlanner.plan(this, allowChaining)
        return plan.dispatches.mapIndexed { index, dispatch ->
            buildStrokeBatch(dispatch, index < plan.dispatches.lastIndex)
        }
    }

    /**
     * 把一批 [DispatchPlan] 翻成 `StrokeDescription` 列表。
     *
     * ⚠️ **`willContinue` 必须全批一致**（DESIGN.md §0.1 的硬约束）：只要本批有一条
     * 标了 `willContinue=true`，下一批就必须**每一条**都 `continueStroke`，不能只继续
     * 其中一部分。所以 [MultiTouchReplayPlanner] 产出的每一批都覆盖**同一组手指**
     * （早抬起的手指补「原地按住」段），这条约束天然成立。
     */
    fun buildStrokeBatch(dispatch: DispatchPlan, willContinue: Boolean): List<StrokeDescription> {
        val strokes = ArrayList<StrokeDescription>(dispatch.strokes.size)
        for (stroke in dispatch.strokes) {
            val path = stroke.points.toPath()
            val duration = stroke.duration.coerceAtLeast(
                MultiTouchReplayPlanner.MIN_STROKE_DURATION_MILLIS
            )
            strokes.add(
                if (willContinue) {
                    // API 26+ 才有 4 参构造；调用方已用 MultiTouchCapability 判过。
                    // ⚠️ startTime 必须用计划里的值（不是 0）：第一段里的「错开按下」
                    // 完全靠它表达。
                    StrokeDescription(path, stroke.startTime, duration, true)
                } else {
                    StrokeDescription(path, stroke.startTime, duration)
                }
            )
        }
        return strokes
    }

    /**
     * 链式补齐的续接：上一批的每条 stroke 各自 `continueStroke` 出本批。
     *
     * @param previous 上一批的 stroke（必须都是 `willContinue=true` 创建的）
     * @param dispatch 本批的计划
     * @param willContinue 本批之后是否还有下一批
     */
    fun continueStrokeBatch(
        previous: List<StrokeDescription>,
        dispatch: DispatchPlan,
        willContinue: Boolean,
    ): List<StrokeDescription> {
        require(previous.size == dispatch.strokes.size) {
            "continueStroke is all-or-none: ${previous.size} strokes to continue, " +
                "${dispatch.strokes.size} planned"
        }
        return dispatch.strokes.mapIndexed { index, stroke ->
            previous[index].continueStroke(
                stroke.points.toPath(),
                0,
                stroke.duration.coerceAtLeast(MultiTouchReplayPlanner.MIN_STROKE_DURATION_MILLIS),
                willContinue,
            )
        }
    }

    fun convertToStrokes(vararg touches: Array<out MotionEvent.PointerCoords>): GestureDescription {
        val strokes = Array(touches.size) {
            val coordsSerial = touches[it]
            val path = Path()
            coordsSerial.forEachIndexed { i, v ->
                if (i == 0) {
                    path.moveTo(v.x, v.y)
                } else {
                    path.lineTo(v.x, v.y)
                }
            }
            makeStandaloneStroke(path, coordsSerial.size * MOTION_EVENT_INJECTION_DELAY_MILLIS)
        }
        return makeGesture(*strokes)
    }
}
