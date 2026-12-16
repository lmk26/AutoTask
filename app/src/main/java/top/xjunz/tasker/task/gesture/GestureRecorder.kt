/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture

import android.graphics.Point
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.uiautomator.PointerGesture
import kotlin.math.hypot
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.task.gesture.capture.CapturedGesture
import top.xjunz.tasker.task.gesture.capture.GestureCaptureSession
import top.xjunz.tasker.task.gesture.capture.MotionEventSource
import top.xjunz.tasker.task.gesture.capture.TouchEventTranslator
import top.xjunz.tasker.task.gesture.capture.TouchObservation

/**
 * A gesture recorder.
 *
 * ## Stage 2 rewrite (multi-pointer capture)
 *
 * The 1.6.9.24 recorder tracked **one** finger only (`pointerIndex == 0`) and, once
 * the 120-move budget ran out, **overwrote the previous point** (`lastMove.x = x`).
 * The overwrite is what destroyed gesture shapes: an L shaped drag came out 71.6px
 * off, a full circle 508.0px off (DESIGN.md §C.4.0, measured with `verify_budget.py`).
 *
 * The rewrite splits the recorder into three layers:
 *
 * | 层 | 文件 | 职责 |
 * |---|---|---|
 * | 平台翻译 | `capture/TouchEventTranslation.kt` + `capture/MotionEventSource.kt` | `MotionEvent` → [TouchObservation]（时间片 + pointerId） |
 * | 采集状态机 | `capture/GestureCaptureSession.kt` | 按指分组、共享时间轴、**永不丢点** |
 * | 出栈降采样 | `capture/GestureSimplifier.kt` | 「按指分组 + 总量约束的 RDP」，只在这里才可能少点 |
 *
 * This file is only the thin Android-facing shell: it owns the long-click watcher,
 * the start delay and the callback plumbing, and hands every touch event to the
 * capture session.
 *
 * ## Zero-regression guarantee for the single-pointer path
 *
 * The capture session reproduces 1.6.9.24's sampling rules exactly (noise gate,
 * still-period folding, the clamped 1..500ms step, and the fact that the release
 * point never becomes a sample). For a single-pointer gesture the produced
 * `PointerGesture` -- and therefore the serialized `serial` -- is **byte for byte
 * identical** to what 1.6.9.24 produced. `analysis-20261205-multitouch-stage2/`
 * contains a differential test that proves this against a literal transcription of
 * the old algorithm (`capture/LegacyRecorderReference.kt`).
 *
 * The single intentional difference: a gesture that produces **more than 120 moves**
 * is no longer decimated by overwriting points; it is decimated by RDP at the end
 * instead. See REPORT.md "取舍与理由".
 *
 * ## Multi-pointer callbacks
 *
 * [Callback.onGestureEnded] keeps its 1.6.9.24 meaning and is **still called for
 * every gesture**: it carries the *primary* pointer (the earliest finger that went
 * down) rendered as a legacy single-pointer gesture, so the existing self-check
 * replay and the existing task recording keep working unchanged.
 *
 * [Callback.onMultiTouchGestureEnded] additionally carries the **full** multi-pointer
 * capture. Stage 3 wires this into the `m1:` encoding; until then it is delivered
 * and ignored (the default implementation does nothing).
 *
 * @author xjunz 2023/02/14
 */
class GestureRecorder(
    looper: Looper,
    /**
     * In monitor mode, touch events will not be intercepted. Only available in
     * superuser process, which requires permission `android.permission.INPUT_EVENT_MONITOR`.
     */
    private val isMonitorMode: Boolean = false
) {

    companion object {
        /**
         * Tick of the long click watcher. Not used for sampling.
         */
        private const val LONG_CLICK_WATCH_INTERVAL_MILLS = 16L
    }

    var extraDelay = 0L

    private val handler = Handler(looper)

    /**
     * The capture session of the gesture currently being recorded.
     *
     * A fresh session is created on every `ACTION_DOWN`, so nothing has to be reset
     * by hand (the old recorder had to clear seven separate fields).
     */
    private var session = GestureCaptureSession()

    private var downX = -1

    private var downY = -1

    private var downTimestamp = 0L

    private var gestureStartDelay = 0L

    private var isPaused = true

    private var callback: Callback? = null

    private var gestureEndTimestamp = -1L

    private var isActive = true

    private var longClickVibrated = false

    private var movedBeyondSlop = false

    /**
     * The full multi-pointer capture of the gesture that just ended.
     *
     * Kept for stage 3 (the `m1:` encoding) and for the UI preview (stage 4).
     */
    var lastCapturedGesture: CapturedGesture? = null
        private set

    private val touchSlop by lazy {
        ViewConfiguration.get(ContextBridge.getContext()).scaledTouchSlop
    }

    private val longClickTimeout by lazy { ViewConfiguration.getLongPressTimeout().toLong() }

    /**
     * Long click detection kept on a timer, exactly as before: a long click is a touch that stays
     * within [touchSlop] of the down point for [longClickTimeout]. This is the *only* remaining
     * timer job and it never touches the recorded samples.
     *
     * ⚠️ **Multi-pointer disables it** (DESIGN.md §C.4, decision D3 "recommended"):
     * a long press is a *screen level* gesture, and with a second finger down the
     * "the finger did not move" premise no longer describes what the user is doing.
     */
    private val longClickWatcher: Runnable = object : Runnable {

        override fun run() {
            if (isPaused) return
            if (!longClickVibrated && !movedBeyondSlop && !session.sawMultiplePointers &&
                SystemClock.uptimeMillis() - downTimestamp >= longClickTimeout
            ) {
                callback?.onLongClickDetected()
                longClickVibrated = true
            }
            handler.postDelayed(this, LONG_CLICK_WATCH_INTERVAL_MILLS)
        }
    }

    val isActivated get() = isActive

    private fun onTouchDown(event: MotionEvent) {
        logcat("GestureRecorder: down")
        isPaused = false
        session = GestureCaptureSession()
        lastCapturedGesture = null
        downX = event.rawX.toInt()
        downY = event.rawY.toInt()
        downTimestamp = event.eventTime
        longClickVibrated = false
        movedBeyondSlop = false
        gestureStartDelay = when {
            // First gesture, no delay considered
            gestureEndTimestamp == -1L -> 0
            // In monitor mode, delay is the gap between two gesture
            isMonitorMode -> SystemClock.uptimeMillis() - gestureEndTimestamp
            // Else delay need to minus gesture performing duration
            else -> SystemClock.uptimeMillis() - gestureEndTimestamp - extraDelay
        }.coerceAtLeast(0)
        callback?.onGestureStarted(gestureStartDelay)
        handler.postDelayed(longClickWatcher, LONG_CLICK_WATCH_INTERVAL_MILLS)
        // Feed the DOWN point into the capture session (it becomes the gesture origin,
        // t = 0, and the first sample of the first pointer).
        feed(event)
    }

    /** Translates a touch event and hands it to the capture session. */
    private fun feed(event: MotionEvent, isMove: Boolean = false) {
        val observation = TouchEventTranslator.translate(MotionEventSource(event)) ?: return
        if (isMove) updateSlop(observation)
        session.onObservation(observation)
    }

    /**
     * Updates the "the finger moved beyond the touch slop" flag.
     *
     * 1.6.9.24 evaluated the gate inside `record()`, which was only called from the MOVE
     * path, on `pointerIndex == 0` only. The rewrite keeps both properties: the gate is
     * evaluated on MOVE events only, and on the pointer that sits at index 0.
     */
    private fun updateSlop(observation: TouchObservation) {
        if (movedBeyondSlop) return
        for (batch in observation.batches) {
            val point = batch.points.firstOrNull { it.pointerIndex == 0 } ?: continue
            if (hypot((point.x - downX).toFloat(), (point.y - downY).toFloat()) > touchSlop) {
                movedBeyondSlop = true
                return
            }
        }
    }

    /**
     * Builds the legacy single-pointer gesture from the capture.
     *
     * The primary pointer (the earliest finger that went down) is rendered the way
     * 1.6.9.24 rendered its single tracked pointer, so the self-check replay and the
     * recorded task are unchanged.
     */
    private fun buildLegacyGesture(captured: CapturedGesture): PointerGesture {
        val primary = captured.primaryPointer()
        if (primary == null || primary.samples.isEmpty()) {
            return PointerGesture(Point(downX, downY), gestureStartDelay)
        }
        val first = primary.samples.first()
        val gesture = PointerGesture(Point(first.x, first.y), gestureStartDelay)
        var previousT = first.t
        for (sample in primary.samples.drop(1)) {
            val duration = sample.t - previousT
            previousT = sample.t
            if (sample.isPause) {
                gesture.pause(duration)
            } else {
                gesture.moveWithDuration(Point(sample.x, sample.y), duration)
            }
        }
        return gesture
    }

    private fun onTouchUp(event: MotionEvent?, isCancelled: Boolean) {
        isPaused = true
        handler.removeCallbacksAndMessages(null)
        if (isCancelled) {
            session.cancel()
            callback?.onGestureCancelled()
            return
        }
        if (event != null) {
            // The release point is deliberately NOT recorded: 1.6.9.24's `recordRelease()`
            // was dead code (the `isPaused` flag was already true when it was called),
            // so the release point never became a sample there either. The release
            // *time* still advances the shared clock so that the pointer's lifetime is
            // correct for the multi-pointer overlap test.
            feed(event)
        }
        val captured = session.build()
        val duration = session.legacyDuration
        lastCapturedGesture = captured
        gestureEndTimestamp = SystemClock.uptimeMillis()
        logcat(
            "GestureRecorder: up pointers=${captured.pointers.size} " +
                "points=${captured.pointers.sumOf { it.samples.size }} dur=$duration"
        )
        // 1.6.9.24 semantics: the legacy gesture of the primary pointer.
        callback?.onGestureEnded(buildLegacyGesture(captured), duration)
        // Stage 2 addition: the full multi-pointer capture.
        callback?.onMultiTouchGestureEnded(captured, duration)
    }

    /**
     * No longer receive touch events and cancel current gesture.
     */
    fun deactivate() {
        if (!isPaused) {
            onTouchUp(null, true)
        }
        isActive = false
        gestureEndTimestamp = -1
        extraDelay = 0
    }

    /**
     * Allow receiving touch events.
     */
    fun activate() {
        isActive = true
    }

    fun setCallback(callback: Callback) {
        this.callback = callback
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isActive) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onTouchDown(event)
            // New finger joins the gesture: the gesture keeps running.
            MotionEvent.ACTION_POINTER_DOWN -> feed(event)
            MotionEvent.ACTION_MOVE -> feed(event, isMove = true)
            // One finger leaves: the gesture keeps running.
            MotionEvent.ACTION_POINTER_UP -> feed(event)
            MotionEvent.ACTION_UP -> onTouchUp(event, false)
            MotionEvent.ACTION_CANCEL -> onTouchUp(null, true)
        }
        return true
    }


    interface Callback {

        fun onLongClickDetected()

        fun onGestureStarted(startDelay: Long)

        fun onGestureEnded(gesture: PointerGesture, duration: Long)

        fun onGestureCancelled()

        /**
         * The full multi-pointer capture of the gesture that just ended.
         *
         * Added in stage 2. The default implementation does nothing, so existing
         * implementors (the inspector overlay) keep compiling and behaving the same.
         *
         * @param captured the raw capture, already simplified by the shared RDP budget
         * @param duration the gesture duration in the 1.6.9.24 sense (sum of the action
         *   durations; the release period is not included, exactly as before)
         */
        fun onMultiTouchGestureEnded(captured: CapturedGesture, duration: Long) {
        }
    }

}
