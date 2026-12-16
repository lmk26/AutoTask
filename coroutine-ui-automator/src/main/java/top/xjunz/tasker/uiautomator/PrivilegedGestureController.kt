/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.uiautomator

import android.graphics.Point
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.PointerGesture
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchReplayPlanner
import top.xjunz.tasker.task.gesture.multitouch.ReplayPath
import top.xjunz.tasker.task.gesture.multitouch.ReplaySupport
import java.util.*

/**
 * @author xjunz 2023/02/23
 */
class PrivilegedGestureController(bridge: CoroutineUiAutomatorBridge) :
    CoroutineGestureController(bridge) {

    override suspend fun performSinglePointerGesture(gesture: PointerGesture): Boolean {
        return performGesture(gesture)
    }

    // ------------------------------------------------------------------ 多指（阶段 3）

    override fun multiTouchSupport(gesture: MultiTouchGesture): ReplaySupport =
        MultiTouchCapability.canReplay(gesture, ReplayPath.PRIVILEGED)

    /**
     * Shizuku / root 通道的多指回放（DESIGN.md §D.4）。
     *
     * ## 为什么这条通道是「无损」的
     *
     * 它注入的是 `MotionEvent` 序列，`ACTION_POINTER_DOWN` / `ACTION_POINTER_UP` 的
     * 索引由 [performGesture] 自己排（`ACTION_POINTER_INDEX_SHIFT`），所以
     * **错开按下与错开抬起都能如实表达** —— 不需要 §D.2 那套「把早抬起的手指延长到
     * 手势结束」的补齐。
     *
     * ⚠️ 这与 DESIGN.md §D.4 的示例代码**刻意不同**：那段示例给每根手指补了
     * `pause(tail)` 以对齐到手势总时长，那是从无障碍通道的保守对齐抄过来的；在
     * 这条通道上补齐反而会**制造**语义损失（抬起的手指变成「一直没抬」）。
     *
     * ## 与单指路径的关系
     *
     * 单指仍然走 [performSinglePointerGesture] → [performGesture] 的老路；
     * 本方法也复用同一个 [performGesture]，只是喂它 N 根手指。所以单指行为零变化。
     */
    override suspend fun performMultiPointerGesture(gesture: MultiTouchGesture): Boolean {
        if (multiTouchSupport(gesture) == ReplaySupport.Unsupported) {
            logcat("GestureCtrl: privileged multi-pointer replay unsupported")
            return false
        }
        val specs = MultiTouchReplayPlanner.pointerGestureSpecs(gesture)
        if (specs.isEmpty()) {
            logcat("GestureCtrl: privileged multi-pointer replay has no pointers")
            return false
        }
        val gestures = specs.map { spec ->
            val pointerGesture = PointerGesture(Point(spec.startX, spec.startY), spec.downTime)
            for (action in spec.actions) {
                pointerGesture.moveWithDuration(Point(action.x, action.y), action.duration)
            }
            pointerGesture
        }
        logcat(
            "GestureCtrl: privileged multi-pointer replay pointers=${specs.size} " +
                "dur=${gesture.duration}ms"
        )
        return performGesture(*gestures.toTypedArray())
    }

    /**
     * Comparator for sorting PointerGestures by start times.
     */
    private val startTimeComparator = Comparator<PointerGesture> { o1, o2 ->
        (o1.delay() - o2.delay()).toInt()
    }

    /**
     * Comparator for sorting PointerGestures by end times.
     *
     * ⚠️ **2026-12 修正（DESIGN.md §H 的 R4）**：原代码是
     * `(o1.delay() + o2.duration() - (o2.delay() + o2.duration()))`
     * —— `o2.duration()` 出现了两次、`o1.duration()` 根本没被用到，于是「按结束时刻
     * 排序」实际退化成「按 delay 排序」。单指时只有一根手指，退化了也看不出来；多指时
     * 它决定**先抬哪根手指**（`PriorityQueue` 用比较器决定出队顺序）。
     *
     * 正确写法：`o1.delay() + o1.duration() - (o2.delay() + o2.duration())`。
     *
     * ⚠️ 注意：`ui-automator` 里的 **Java 原版 `GestureController.java:49-54` 也有同一个
     * 笔误**（DESIGN.md §H 的 R4 说原版是正确写法，那是错的 —— 已逐行核对）。所以这是
     * 一处**上游就有的 bug**，本阶段顺手修掉，不是本工程引入的。
     */
    private val endTimeComparator = Comparator<PointerGesture> { o1, o2 ->
        (o1.delay() + o1.duration() - (o2.delay() + o2.duration())).toInt()
    }

    /**
     * Performs the given gesture as represented by the given [PointerGesture]s.
     *
     *
     * Each [PointerGesture] represents the actions of a single pointer from the time when it
     * is first touched down until the pointer is released. To perform the gesture, this method
     * tracks the locations of each pointer and injects [MotionEvent]s as appropriate.
     *
     * @param gestures One or more [PointerGesture]s which define the gesture to be performed.
     */
    private fun performGesture(vararg gestures: PointerGesture): Boolean {
        // Initialize pointers
        var count = 0
        val pointers: MutableMap<PointerGesture, Pointer> = HashMap()
        for (g in gestures) {
            pointers[g] = Pointer(count++, g.start())
        }

        // Initialize MotionEvent arrays
        val properties = ArrayList<MotionEvent.PointerProperties>()
        val coordinates = ArrayList<MotionEvent.PointerCoords>()

        // Track active and pending gestures
        val active = PriorityQueue(gestures.size, endTimeComparator)
        val pending = PriorityQueue(gestures.size, startTimeComparator)
        pending.addAll(listOf(*gestures))

        // Record the start time
        val startTime = SystemClock.uptimeMillis()

        // Loop
        var event: MotionEvent?
        var elapsedTime: Long = 0
        while (!pending.isEmpty() || !active.isEmpty()) {

            // Touchdown any new pointers
            while (!pending.isEmpty() && elapsedTime > pending.peek()!!.delay()) {
                val gesture = pending.remove()
                val pointer = pointers[gesture]

                // Add the pointer to the MotionEvent arrays
                properties.add(pointer!!.prop)
                coordinates.add(pointer.coords)

                // Touch down
                var action = MotionEvent.ACTION_DOWN
                if (!active.isEmpty()) {
                    // Use ACTION_POINTER_DOWN for secondary pointers. The index is stored at
                    // ACTION_POINTER_INDEX_SHIFT.
                    action = (MotionEvent.ACTION_POINTER_DOWN
                            + (properties.size - 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                }
                event = getMotionEvent(
                    startTime, startTime + elapsedTime, action, properties, coordinates
                )
                if (!bridge.uiAutomation.injectInputEvent(event, true)) {
                    return false
                }

                // Move the PointerGesture to the active list
                active.add(gesture)
            }

            // Touch up any completed pointers
            while (!active.isEmpty()
                && elapsedTime > active.peek()!!.delay() + active.peek()!!.duration()
            ) {
                val gesture = active.remove()
                val pointer = pointers[gesture]

                // Update pointer positions
                pointer!!.updatePosition(gesture.end())
                for (current in active) {
                    pointers[current]!!.updatePosition(current.pointAt(elapsedTime))
                }
                var action = MotionEvent.ACTION_UP
                val index = properties.indexOf(pointer.prop)
                if (!active.isEmpty()) {
                    action = (MotionEvent.ACTION_POINTER_UP
                            + (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                }
                event = getMotionEvent(
                    startTime, startTime + elapsedTime, action, properties, coordinates
                )
                if (!bridge.uiAutomation.injectInputEvent(event, true)) {
                    return false
                }
                properties.removeAt(index)
                coordinates.removeAt(index)
            }

            // Move any active pointers
            for (gesture in active) {
                val pointer = pointers[gesture]
                pointer!!.updatePosition(gesture.pointAt(elapsedTime - gesture.delay()))
            }
            if (!active.isEmpty()) {
                event = getMotionEvent(
                    startTime, startTime + elapsedTime, MotionEvent.ACTION_MOVE,
                    properties, coordinates
                )
                if (!bridge.uiAutomation.injectInputEvent(event, true)) {
                    return false
                }
            }
            elapsedTime = SystemClock.uptimeMillis() - startTime
        }
        return true
    }

    /**
     * Helper function to obtain a MotionEvent.
     */
    private fun getMotionEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        properties: List<MotionEvent.PointerProperties>,
        coordinates: List<MotionEvent.PointerCoords>
    ): MotionEvent {
        val props = properties.toTypedArray()
        val coords = coordinates.toTypedArray()
        return MotionEvent.obtain(
            downTime, eventTime, action, props.size, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
    }

    /**
     * Helper class which tracks an individual pointer as part of a MotionEvent.
     */
    private class Pointer(id: Int, point: Point) {

        var prop: MotionEvent.PointerProperties = MotionEvent.PointerProperties()

        var coords: MotionEvent.PointerCoords

        init {
            prop.id = id
            prop.toolType = Configurator.getInstance().toolType
            coords = MotionEvent.PointerCoords()
            coords.pressure = 1f
            coords.size = 1f
            coords.x = point.x.toFloat()
            coords.y = point.y.toFloat()
        }

        fun updatePosition(point: Point) {
            coords.x = point.x.toFloat()
            coords.y = point.y.toFloat()
        }
    }
}