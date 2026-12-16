/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.uiautomator

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.os.Build
import androidx.test.uiautomator.PointerGesture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchReplayPlanner
import top.xjunz.tasker.task.gesture.multitouch.ReplayPath
import top.xjunz.tasker.task.gesture.multitouch.ReplaySupport
import top.xjunz.tasker.uiautomator.GestureGenerator.convertToStrokes

/**
 * @author xjunz 2021/9/20
 */
class A11yGestureController(
    private val service: AccessibilityService,
    bridge: CoroutineUiAutomatorBridge
) : CoroutineGestureController(bridge) {

    private fun StrokeDescription.buildGesture(): GestureDescription {
        return GestureDescription.Builder().addStroke(this).build()
    }

    /**
     * **Note**: This implementation will ignore [PointerGesture.delay]. If it matters, use
     * suspend [performSinglePointerGesture] instead.
     */
    fun performSinglePointerGesture(
        notifyDurationChanges: Boolean,
        gesture: PointerGesture,
        resultCallback: ((currentDuration: Long, succeeded: Boolean?) -> Unit)?,
    ) {
        val strokes = gesture.convertToStrokes()
        var index = 0
        var duration = 0L
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                super.onCompleted(gestureDescription)
                duration += gestureDescription.getStroke(0).duration
                if (++index <= strokes.lastIndex) {
                    if (notifyDurationChanges) {
                        resultCallback?.invoke(duration, null)
                    }
                    if (!service.dispatchGesture(strokes[index].buildGesture(), this, null)) {
                        // dispatchGesture() returning false means the connection is gone, and the
                        // system will never call onCompleted/onCancelled: report the failure now
                        // instead of leaving the caller waiting for a callback that cannot come.
                        logcat("GestureCtrl: dispatch rejected i=$index strokes=${strokes.size}")
                        resultCallback?.invoke(duration, false)
                    }
                } else {
                    // The success path used to log nothing at all, so "did the replay actually
                    // run?" could not be answered from an exported trace: `GestureCtrl:` only
                    // ever appeared on failures. Keep it in PERSIST_KEYS.
                    logcat("GestureCtrl: replay ok idx=$index strokes=${strokes.size} dur=${duration}ms")
                    resultCallback?.invoke(duration, true)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                super.onCancelled(gestureDescription)
                // Without this line a cancelled injection is indistinguishable from a synchronous
                // dispatchGesture()==false, which made the "ok=false" field reports unreadable.
                logcat(
                    "GestureCtrl: cancelled idx=$index strokes=${strokes.size} " +
                        "dur=${duration}ms"
                )
                resultCallback?.invoke(duration, false)
            }
        }
        if (!service.dispatchGesture(strokes[0].buildGesture(), callback, null)) {
            logcat("GestureCtrl: dispatch rejected i=0 strokes=${strokes.size}")
            resultCallback?.invoke(0L, false)
        }
    }

    override suspend fun performSinglePointerGesture(gesture: PointerGesture): Boolean {
        return performSinglePointerGestures(gesture, null)
    }

    /**
     * Suspends until the gesture finishes, reporting progress through [onProgress] so a progress
     * bar can move while it runs. Unlike the callback overload this really suspends, which is what
     * lets a caller wrap it in `withTimeoutOrNull`.
     */
    suspend fun performSinglePointerGesture(
        gesture: PointerGesture,
        onProgress: ((currentDuration: Long) -> Unit)?
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        delay(gesture.delay())
        onProgress?.invoke(0L)
        performSinglePointerGesture(onProgress != null, gesture) { curDuration, isSucceeded ->
            if (isSucceeded != null) {
                deferred.complete(isSucceeded)
            } else {
                onProgress?.invoke(curDuration)
            }
        }
        return deferred.await()
    }

    suspend fun performSinglePointerGestures(
        gesture: PointerGesture,
        onDurationChanged: ((curDuration: Long, curGestureFinished: Boolean) -> Unit)?
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        delay(gesture.delay())
        onDurationChanged?.invoke(0, false)
        performSinglePointerGesture(
            onDurationChanged != null, gesture
        ) { curDuration, isSucceeded ->
            if (isSucceeded != null) {
                onDurationChanged?.invoke(curDuration, isSucceeded)
                deferred.complete(isSucceeded)
            } else {
                onDurationChanged?.invoke(curDuration, false)
            }
        }
        return deferred.await()
    }

    // ------------------------------------------------------------------ 多指（阶段 3）

    override fun multiTouchSupport(gesture: MultiTouchGesture): ReplaySupport =
        MultiTouchCapability.canReplay(gesture, ReplayPath.A11Y)

    /**
     * 无障碍通道的多指回放（DESIGN.md §D.1 / §D.3）。
     *
     * 与单指路径的关系：**互不影响**。单指走 [performSinglePointerGesture] 的原有
     * 「按段串行 dispatch」逻辑，一行没改；多指走这里。
     *
     * 派发形态：一条手指 = 一条 stroke，**全部放进同一个 `GestureDescription`**。
     * 错开抬起时按 §D.2 的保守方案链式派发（每批 `continueStroke`），并把早抬起的
     * 手指补齐到手势结束（`DegradedExtendedTails`）。
     */
    override suspend fun performMultiPointerGesture(gesture: MultiTouchGesture): Boolean {
        val support = multiTouchSupport(gesture)
        if (support == ReplaySupport.Unsupported) {
            logcat(
                "GestureCtrl: multi-pointer replay unsupported " +
                    "pointers=${gesture.pointers.size} api=${Build.VERSION.SDK_INT}"
            )
            return false
        }
        // 错开抬起只有在 API 26+ 才能用 continueStroke 表达；24/25 上能力判定已经
        // 把这种手势判成 Unsupported，这里再兜一次，避免构造出非法的 StrokeDescription。
        val allowChaining = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        val plan = MultiTouchReplayPlanner.plan(gesture, allowChaining)
        if (plan.dispatches.isEmpty()) {
            logcat("GestureCtrl: multi-pointer replay has no dispatches")
            return false
        }
        logcat(
            "GestureCtrl: multi-pointer replay start pointers=${gesture.pointers.size} " +
                "batches=${plan.dispatches.size} support=$support dur=${plan.totalDuration}ms"
        )
        // ⚠️ 批次之间用 continueStroke 串起来，所以必须**按顺序**构造：第 i+1 批是从
        // 第 i 批的 StrokeDescription 上 continueStroke() 出来的。这是 §0.1 的硬约束
        // 「本批有任何一条 willContinue=true，下一批每条都要 continue」的落点。
        val first = GestureGenerator.buildStrokeBatch(
            plan.dispatches[0], willContinue = plan.dispatches.size > 1
        )
        if (first.isEmpty()) {
            logcat("GestureCtrl: multi-pointer replay has no strokes")
            return false
        }
        var previous: List<StrokeDescription> = first
        var index = 0
        while (true) {
            if (!dispatchBatch(previous)) return false
            if (++index > plan.dispatches.lastIndex) return true
            previous = GestureGenerator.continueStrokeBatch(
                previous,
                plan.dispatches[index],
                willContinue = index < plan.dispatches.lastIndex,
            )
        }
    }

    /**
     * 派发一批 stroke，等 `onCompleted` 再返回。
     *
     * `dispatchGesture()` 返回 false 表示服务连接已断：系统**不会**再回调
     * `onCompleted`/`onCancelled`，必须立刻报告失败，否则调用方会永远等一个不可能到的
     * 回调（`withTimeoutOrNull` 只能兜住，代价是白等一个超时）。
     */
    private suspend fun dispatchBatch(strokes: List<StrokeDescription>): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val gesture = GestureDescription.Builder().apply {
            strokes.forEach { addStroke(it) }
        }.build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) {
                super.onCompleted(gestureDescription)
                deferred.complete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                super.onCancelled(gestureDescription)
                logcat("GestureCtrl: multi-pointer batch cancelled strokes=${strokes.size}")
                deferred.complete(false)
            }
        }
        if (!service.dispatchGesture(gesture, callback, null)) {
            logcat("GestureCtrl: multi-pointer dispatch rejected strokes=${strokes.size}")
            return false
        }
        return deferred.await()
    }
}
