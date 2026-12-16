/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.inspector.overlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.test.uiautomator.PointerGesture
import kotlinx.coroutines.*
import kotlinx.coroutines.android.awaitFrame
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.OverlayInspectorBinding
import top.xjunz.tasker.ktx.*
import top.xjunz.tasker.service.a11yAutomatorService
import top.xjunz.tasker.task.applet.util.IntValueUtil
import top.xjunz.tasker.task.gesture.GestureRecorder
import top.xjunz.tasker.task.gesture.SerializableInputEvent
import top.xjunz.tasker.task.inspector.FloatingInspector
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.task.inspector.StableNodeInfo
import top.xjunz.tasker.task.inspector.StableNodeInfo.Companion.freeze
import top.xjunz.tasker.ui.main.EventCenter

/**
 * @author xjunz 2022/10/16
 */
class InspectorViewOverlay(inspector: FloatingInspector) :
    FloatingInspectorOverlay<OverlayInspectorBinding>(inspector), GestureRecorder.Callback {

    companion object {
        /** Grace period between "finger lifted" and "injection starts"; also lets the drawn path clear. */
        const val DELAY_PERFORM_GESTURE = 50

        /**
         * Extra margin on top of the gesture's own length for the post-recording self-check.
         *
         * `dispatchGesture()` may return false (service connection lost) and then the system
         * **never** delivers `onCompleted`/`onCancelled`, so without a bound the mask would stay
         * hidden forever. The gesture's own duration is added to this margin so that a long
         * recording cannot time out just for being long. Kept here as the single definition; do
         * not repeat the literal elsewhere.
         */
        const val GESTURE_REPLAY_TIMEOUT_MILLS = 3000L
    }

    /** The self-check replay of the last recorded gesture, if one is pending or running. */
    private var replayJob: Job? = null

    override fun modifyLayoutParams(base: WindowManager.LayoutParams) {
        base.width = WindowManager.LayoutParams.MATCH_PARENT
        base.height = WindowManager.LayoutParams.MATCH_PARENT
    }

    private val gestureRecorder = GestureRecorder(Looper.getMainLooper())

    private var screenshot: Bitmap? = null

    private var windowNode: StableNodeInfo? = null

    override fun onOverlayInflated() {
        gestureRecorder.setCallback(this)
        binding.apply {
            gestureRecorderView.setRecorder(gestureRecorder)
            inspectorView.setOnNodeClickListener {
                vm.highlightNode.setValueIfDistinct(it)
            }
            inspectorView.setOnNodeSelectedListener {
                vm.highlightNode.setValueIfDistinct(it)
            }
            inspector.observeTransient(vm.onKeyLongPressed) {
                inspectorView.onKeyLongPress(it, null)
            }
            inspector.observeTransient(vm.onKeyUpOrCancelled) {
                inspectorView.onKeyUp(it, null)
            }
            inspector.observe(vm.pinScreenShot) {
                if (it && screenshot != null) {
                    inspectorView.background = BitmapDrawable(context.resources, screenshot)
                } else {
                    inspectorView.background = null
                }
            }
            inspector.observe(vm.showGrids) {
                if (!inspectorView.hasNodeInfo() && windowNode != null) {
                    inspectorView.setRootNode(windowNode!!)
                    vm.currentNodeTree.value = windowNode
                }
                if (it) {
                    inspectorView.showLayoutBounds()
                } else {
                    inspectorView.hideLayoutBounds()
                }
            }
            inspector.observe(vm.isCollapsed) {
                if (it) {
                    rootView.isVisible = false
                    if (vm.currentMode eq InspectorMode.UI_OBJECT) {
                        screenshot?.recycle()
                        screenshot = null
                        windowNode = null
                        vm.highlightNode.value = null
                        inspectorView.clearNode()
                        inspectorView.background = null
                    } else if (vm.currentMode eq InspectorMode.GESTURE_RECORDER) {
                        gestureRecorder.deactivate()
                        vm.isRecordingGesture.value = false
                    }
                } else {
                    rootView.isVisible = true
                    if (vm.currentMode eq InspectorMode.GESTURE_RECORDER) {
                        if (vm.recordedEvents.require().isEmpty()) {
                            vm.makeToast(R.string.tip_gesture_recorder)
                            gestureRecorder.activate()
                            vm.clearAllRecordedEvents()
                            vm.isRecordingGesture.value = true
                        } else {
                            rootView.isVisible = false
                        }
                    } else if (vm.currentMode eq InspectorMode.TASK_ASSISTANT) {
                        rootView.isVisible = false
                    } else if (vm.currentMode eq InspectorMode.UI_OBJECT) {
                        captureWindowSnapshot()
                    }
                }
            }
            inspector.observe(vm.highlightNode) {
                inspectorView.highlightNode = it
                inspectorView.invalidate()
            }
            inspector.observe(vm.currentMode) {
                inspectorView.isVisible =
                    it == InspectorMode.COORDS || it == InspectorMode.UI_OBJECT
                gestureRecorderView.isVisible = it == InspectorMode.GESTURE_RECORDER
            }
            inspector.observeTransient(vm.onCoordinateSelected) {
                if (binding.inspectorView.isPointerMoved()) {
                    EventCenter.routeEvent(
                        FloatingInspector.EVENT_COORDINATE_SELECTED,
                        IntValueUtil.composeXY(
                            binding.inspectorView.getCoordinateX(),
                            binding.inspectorView.getCoordinateY()
                        )
                    )
                } else {
                    toast(R.string.error_no_coordinate_selected)
                }
            }
            inspector.observeTransient(vm.onComponentSelected) {
                if (vm.currentComponent.isNull()) {
                    toast(R.string.error_no_selection)
                } else {
                    EventCenter.routeEvent(
                        FloatingInspector.EVENT_COMPONENT_SELECTED,
                        vm.currentComponent.require()
                    )
                }
            }
            inspector.observeTransient(vm.requestRecordingState) {
                if (!it) {
                    // Drop any pending self-check replay. The flag is flipped first: the replay's
                    // `finally` consults it to decide whether the mask belongs to the recorder or
                    // to the showcase panel that is about to open.
                    vm.isRecordingGesture.value = false
                    cancelReplay()
                }
                rootView.isVisible = it
                if (it) {
                    gestureRecorder.activate()
                } else {
                    gestureRecorder.deactivate()
                    vm.showGestures.value = true
                }
                vm.isRecordingGesture.value = it
            }
            inspector.observeTransient(vm.requestReplayGestures) {
                inspector.lifecycleScope.launch {
                    delay(300)
                    for (event in it) {
                        if (event.type == SerializableInputEvent.INPUT_TYPE_KEY) {
                            event.execute()
                        } else if (event.isMultiPointer()) {
                            // Stage 3: replay the recorded multi-touch gesture as such. The
                            // per-stroke progress callback does not exist on this path, so the
                            // playback view is only told the gesture started / ended.
                            vm.onGesturePlaybackStarted.value = event.getGesture()
                            val multi = event.getMultiTouchGesture()
                            val ok = if (multi == null) false else
                                a11yAutomatorService.gestureController
                                    .performMultiPointerGesture(multi)
                            vm.currentGesturePlaybackDuration.value = multi?.duration ?: 0L
                            if (!ok) {
                                vm.makeToast(R.string.error_gesture_replay_failed)
                            }
                            vm.onGesturePlaybackEnded.value = true
                        } else a11yAutomatorService.gestureController.performSinglePointerGestures(
                            event.getGesture()
                        ) { curDuration, finished ->
                            if (finished) {
                                vm.onGesturePlaybackEnded.value = true
                            } else if (curDuration == 0L) {
                                vm.onGesturePlaybackStarted.value = event.getGesture()
                            } else {
                                vm.currentGesturePlaybackDuration.value = curDuration
                            }
                        }
                    }
                    a11yAutomatorService.uiAutomatorBridge.waitForIdle(300, 3000)
                    if (vm.showGestures.isNotTrue) {
                        vm.makeToast(R.string.playback_finished)
                        vm.showGestures.value = true
                    }
                }
            }
        }
    }

    private fun captureWindowSnapshot() {
        val windowRoot = a11yAutomatorService.rootInActiveWindow
        if (windowRoot == null) {
            toast(R.string.inspect_failed.text)
            vm.isCollapsed.value = true
            return
        }
        inspector.lifecycleScope.launch(Dispatchers.Default) {
            windowNode = windowRoot.freeze()
            vm.showGrids.notifySelfChanged(true)
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        rootView.isVisible = false
        rootView.doOnPreDraw {
            inspector.lifecycleScope.launch {
                awaitFrame()
                a11yAutomatorService.takeScreenshot(
                    Display.DEFAULT_DISPLAY, Dispatchers.Main.asExecutor(), screenshotCallback
                )
            }
        }
    }

    private val screenshotCallback by lazy {

        @RequiresApi(Build.VERSION_CODES.R)
        object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                try {
                    result.hardwareBuffer.use { buffer ->
                        screenshot = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            ?.clip(binding.inspectorView.visibleBounds)
                    }
                } catch (t: Throwable) {
                    t.logcatStackTrace()
                    vm.makeToast(R.string.screenshot_failed.str)
                }
                vm.pinScreenShot.notifySelfChanged()
                rootView.isVisible = true
            }

            override fun onFailure(errorCode: Int) {
                vm.makeToast(R.string.format_screenshot_failed.format(errorCode))
                vm.pinScreenShot.notifySelfChanged()
                rootView.isVisible = true
            }
        }
    }

    override fun onLongClickDetected() {
        binding.gestureRecorderView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    override fun onGestureStarted(startDelay: Long) {
        // A finger is down. This is only reachable while the mask is still visible, i.e. inside
        // the DELAY_PERFORM_GESTURE window of the previous gesture's self-check: the user has
        // already begun the next stroke, so the pending replay is obsolete. Dropping it here keeps
        // the recorder responsive instead of hiding the mask under the user's finger.
        cancelReplay()
    }

    /**
     * A gesture was just recorded: replay it once on screen, and only save it if that worked.
     *
     * This is the original behaviour the app always had; the self-check is what tells the user
     * "the gesture got in, and it runs". Two things make it safe for consecutive recording:
     *
     * 1. **The replay never waits.** The gesture carries `delay = ` the gap to the *previous*
     *    gesture (user hesitation); `GestureRecorder` needs that for the task, but a self-check
     *    that sleeps for it at 1928ms of hesitation + 216ms of gesture blew the 3000ms bound in
     *    the field. [PointerGesture.noDelay] is a shallow copy sharing the action list, which is
     *    safe here because the replay only reads it -- and it keeps the `start === end` pause
     *    discriminator intact.
     * 2. **The mask always comes back.** The mask must be hidden while injecting (otherwise the
     *    injected stroke lands on our own full-screen window and the app underneath never moves),
     *    so the hide/restore pair lives in `try/finally` with a timeout guard: a `dispatchGesture`
     *    that never calls back must not strand the recorder.
     *
     * If the user starts drawing again during the replay the job is cancelled from
     * [onGestureStarted] and the mask is restored by the same `finally`.
     */
    override fun onGestureEnded(gesture: PointerGesture, duration: Long) {
        binding.gestureRecorderView.clearDrawingPath()
        val start = SystemClock.uptimeMillis()
        // The full multi-pointer capture of this very gesture, if it was a real multi-touch one.
        // Read it BEFORE launching: the next ACTION_DOWN clears it, and the coroutine below
        // runs later.
        val captured = gestureRecorder.lastCapturedGesture
        replayJob?.cancel()
        replayJob = inspector.lifecycleScope.launch {
            var ok: Boolean? = null
            // The mask is only hidden right before injecting; before that the recorder still owns
            // the touch stream (see the extraDelay note in `finally`).
            var maskHidden = false
            try {
                delay(DELAY_PERFORM_GESTURE.toLong())
                rootView.isVisible = false
                maskHidden = true
                logcat("InspectorViewOverlay: hide for replay dur=${gesture.duration()}ms")
                vm.onGesturePlaybackStarted.value = gesture
                ok = withTimeoutOrNull(GESTURE_REPLAY_TIMEOUT_MILLS + gesture.duration()) {
                    // noDelay(): see the kdoc above -- never replay the user's hesitation.
                    if (captured != null && captured.isMultiPointerGesture) {
                        // Stage 3: the self-check must exercise the SAME path the task will use,
                        // otherwise a multi-touch recording would be "verified" by a single-finger
                        // replay and only fail when the task actually runs. Progress is reported in
                        // one step: the multi-pointer path has no per-stroke callback.
                        a11yAutomatorService.gestureController.performMultiPointerGesture(
                            captured.toMultiTouchGesture()
                        )
                    } else {
                        a11yAutomatorService.gestureController.performSinglePointerGesture(
                            gesture.noDelay()
                        ) { curDuration ->
                            vm.currentGesturePlaybackDuration.value = curDuration
                        }
                    }
                }
                when (ok) {
                    true -> {
                        // Only a replay that actually completed is worth keeping.
                        vm.recordGesture(gesture, captured)
                        logcat("InspectorViewOverlay: replay ok dur=${gesture.duration()}ms")
                    }
                    false -> vm.makeToast(R.string.error_gesture_replay_failed)
                    null -> vm.makeToast(R.string.error_gesture_replay_timeout)
                }
            } catch (c: CancellationException) {
                // The user touched down again (or recording was stopped): not an error.
                logcat("InspectorViewOverlay: replay cancelled hidden=$maskHidden")
                throw c
            } catch (t: Throwable) {
                t.logcatStackTrace()
                vm.makeToast(R.string.error_gesture_replay_failed)
            } finally {
                // Unconditional: exception, timeout, cancellation, or a callback that never came.
                rootView.isVisible = true
                vm.onGesturePlaybackEnded.value = true
                logcat("InspectorViewOverlay: restore ok=$ok")
                if (vm.isRecordingGesture.isTrue) {
                    // Recording continues: hand the touch stream straight back to the recorder
                    // (normally a no-op -- it stayed active, it was only visually covered).
                    gestureRecorder.activate()
                } else {
                    // Recording was stopped while the replay ran: the showcase panel now owns the
                    // screen, so a full-screen mask would block it and strand the user.
                    rootView.isVisible = false
                }
                // GestureRecorder subtracts this from the gap to the next DOWN: it declares "time
                // this class spent on its own business, not an interval the user intended", so the
                // recorded interval stays the user's real hesitation and task replay reproduces it.
                // Only the window in which we actually owned the touch stream counts; if the user
                // already started drawing, that elapsed time is theirs and must not be subtracted.
                gestureRecorder.extraDelay =
                    if (maskHidden) SystemClock.uptimeMillis() - start else 0L
            }
        }
    }

    /** Drop a pending/running self-check replay; the mask is restored by its own `finally`. */
    private fun cancelReplay() {
        replayJob?.let {
            if (it.isActive) logcat("InspectorViewOverlay: cancel replay")
            it.cancel()
        }
        replayJob = null
    }

    override fun onGestureCancelled() {
        binding.gestureRecorderView.clearDrawingPath()
    }
}