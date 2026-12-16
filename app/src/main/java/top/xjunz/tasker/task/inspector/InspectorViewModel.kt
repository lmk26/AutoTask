/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.inspector

import android.os.SystemClock
import androidx.lifecycle.MutableLiveData
import androidx.test.uiautomator.PointerGesture
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.gesture.SerializableInputEvent
import top.xjunz.tasker.task.gesture.capture.CapturedGesture

/**
 * @author xjunz 2022/10/13
 */
class InspectorViewModel {

    val toastText = MutableLiveData<CharSequence?>()

    val currentComponent = MutableLiveData<ComponentInfoWrapper>()

    val currentMode = MutableLiveData<InspectorMode>()

    val onKeyUpOrCancelled = MutableLiveData<Int>()

    val onKeyLongPressed = MutableLiveData<Int>()

    val onCoordinateSelected = MutableLiveData<Boolean>()

    val onComponentSelected = MutableLiveData<Boolean>()

    val isCollapsed = MutableLiveData(true)

    val showGamePad = MutableLiveData(false)

    val showNodeInfo = MutableLiveData(false)

    val showGrids = MutableLiveData(true)

    val pinScreenShot = MutableLiveData(true)

    val currentNodeTree = MutableLiveData<StableNodeInfo?>()

    val showNodeTree = MutableLiveData(false)

    val showGestures = MutableLiveData<Boolean>()

    val highlightNode = MutableLiveData<StableNodeInfo>()

    val isConfirmButtonEnabled = MutableLiveData(true)

    private val _recordedEvents = mutableListOf<SerializableInputEvent>()

    val recordedEvents = MutableLiveData(_recordedEvents)

    val isRecordingGesture = MutableLiveData<Boolean>()

    val isCaptureSelecting = MutableLiveData(false)

    val requestRecordingState = MutableLiveData<Boolean>()

    val requestReplayGestures = MutableLiveData<Collection<SerializableInputEvent>>()

    val onGesturePlaybackStarted = MutableLiveData<PointerGesture>()

    val currentGesturePlaybackDuration = MutableLiveData<Long>()

    val onGesturePlaybackEnded = MutableLiveData<Boolean>()

    val requestLaunchOneshotTask = MutableLiveData<XTask>()

    var windowWidth: Int = -1

    var windowHeight: Int = -1

    var bubbleX: Int = 0

    var bubbleY: Int = 0

    var currentRunningOneshotTask: XTask? = null

    private var previousRecordTimestamp = -1L

    fun makeToast(any: Any?, post: Boolean = false) {
        val text = when (any) {
            is Int -> any.text
            is CharSequence -> any
            else -> any.toString()
        }
        if (post) {
            toastText.postValue(text)
        } else {
            toastText.value = text
        }
    }

    fun onConfigurationChanged() {
        // Collapse the inspector and dismiss node info and node tree overlays
        isCollapsed.value = true
        showNodeInfo.value = false
        showNodeTree.value = false
    }

    /**
     * 记录一条刚录完的手势。
     *
     * @param gesture 主指的旧格式手势（`GestureRecorder.onGestureEnded` 给的）
     * @param captured 完整的多指采集结果；为 `null` 或「不是同时多指」时
     *   落盘仍是**旧格式**，与 1.6.9.24 逐字节相同（阶段 3 硬约束 2）。
     */
    fun recordGesture(gesture: PointerGesture, captured: CapturedGesture? = null) {
        _recordedEvents.add(SerializableInputEvent.wrap(gesture, captured))
        previousRecordTimestamp = SystemClock.uptimeMillis()
    }

    fun recordKeyEvent(keyCode: Int) {
        if (previousRecordTimestamp == -1L) {
            _recordedEvents.add(SerializableInputEvent.wrap(keyCode))
        } else {
            _recordedEvents.add(
                SerializableInputEvent.wrap(
                    keyCode, SystemClock.uptimeMillis() - previousRecordTimestamp
                )
            )
        }
        previousRecordTimestamp = SystemClock.uptimeMillis()
    }

    fun clearAllRecordedEvents() {
        _recordedEvents.clear()
        previousRecordTimestamp = -1
        isConfirmButtonEnabled.value = false
    }
}