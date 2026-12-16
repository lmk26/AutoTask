/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

/**
 * **1.6.9.24 的采样算法**的纯 Kotlin 复刻（**只用于差分测试，不进 App 运行时**）。
 *
 * ## 为什么要有这份复刻
 *
 * 硬约束 3 要求「单指录制出来的结果与 1.6.9.24 现行为等价」。
 * 「等价」必须能被**证明**，而不是靠人眼比对。所以这里把旧版
 * `GestureRecorder.kt`（360 行，sha256=75ff7219…）的算法**逐行翻译**成纯 Kotlin：
 *
 * - 没有 android 依赖 → 可以离线编译 + 跑；
 * - 喂同一串合成触摸事件 → 两边的输出必须**逐字节相同**。
 *
 * ## 这份复刻刻意保留的「反直觉」行为
 *
 * 1. **抬手不加点**：`onTouchUp` 先把 `isPaused = true`，再调 `recordRelease()`，
 *    而 `recordRelease()` 第一行是 `if (isPaused) return` → **死代码**。
 *    所以抬手点不进 `samples`，抬手事件与最后一次 MOVE 之间的时间差也被丢弃。
 *    （实测确认，见 REPORT.md「发现 1」）
 * 2. **超预算后门限变大**：`threshold = if (moveCount < MAX_POINTS) 3f else 12f`。
 *    旧版超 120 点后，噪声门限从 3px 变成 12px → 采样密度下降。
 *    新实现**没有**这个分支（录制期间永不丢点），所以
 *    **超 120 点的单指手势与旧版不等价**（这是刻意的，见 REPORT.md「取舍」）。
 *    差分测试因此只在 **≤ 120 个 move** 的范围内要求逐字节相同。
 * 3. **超预算覆盖上一个点**：`lastMove.x = x`（形状毁坏的根因）。
 * 4. **DOWN 点不产 sample**：旧版 `samples` 的第一项是第一个 move；
 *    DOWN 点只作为 `PointerGesture` 的构造起点存在。
 *
 * ## 忠实度声明
 *
 * 本类**只**复刻旧版的采样算法（哪些点被记、每个点的坐标与时长），
 * 不复刻 `PointerGesture` 的构造（那是 Java 的 uiautomator 类）。
 * 输出用与旧版 `SerializableInputEvent.flattenToString()` **逐字节相同**的
 * 十六进制串表示，由 [LegacyFlatten] 产生。
 */
object LegacyRecorderReference {

    /** 旧版 `GestureRecorder.MIN_DISTANCE_PX = 3f`。 */
    const val MIN_DISTANCE_PX = 3.0f

    /** 旧版 `GestureRecorder.STILL_ENTER_MILLS = 40L`。 */
    const val STILL_ENTER_MILLIS = 40L

    /** 旧版 `GestureRecorder.MAX_POINTS = 120`。 */
    const val MAX_POINTS = 120

    /** 旧版 `GestureRecorder.DECIMATE_DISTANCE_PX = 12f`。 */
    const val DECIMATE_DISTANCE_PX = 12.0f

    /** 旧版 `GestureRecorder.MIN_STEP_MILLS = 1L`。 */
    const val MIN_STEP_MILLS = 1L

    /** 旧版 `GestureRecorder.MAX_STEP_MILLS = 500L`。 */
    const val MAX_STEP_MILLS = 500L

    /** 旧版的一个采样点（`GestureRecorder.Sample`）。 */
    data class Sample(var x: Int, var y: Int, var duration: Long, val isPause: Boolean)

    /**
     * 旧版录制器的状态机。
     *
     * 用法与旧版一致：`onDown` → 若干 `onMove` → `onUp`。
     */
    class Recorder {

        /** DOWN 点的坐标（旧版的 `downX` / `downY`，屏幕绝对坐标）。 */
        var downX = -1
            private set

        var downY = -1
            private set

        private var lastEventTimestamp = 0L
        private var lastRecordedX = -1
        private var lastRecordedY = -1
        private var holdingDuration = 0L
        private var gestureDuration = 0L
        private var moveCount = 0
        private var isPaused = true

        val samples = ArrayList<Sample>(MAX_POINTS + 8)

        fun onDown(x: Int, y: Int, t: Long) {
            isPaused = false
            downX = x
            downY = y
            lastEventTimestamp = t
            lastRecordedX = x
            lastRecordedY = y
            holdingDuration = 0
            gestureDuration = 0
            moveCount = 0
            samples.clear()
        }

        fun onMove(x: Int, y: Int, t: Long) {
            record(x, y, t)
        }

        fun onUp(x: Int, y: Int, t: Long) {
            isPaused = true
            // 旧版顺序：isPaused = true → recordRelease(...) → flushHolding()
            // recordRelease 的 `if (isPaused) return` 让它变成死代码。
            recordRelease(x, y, t)
            flushHolding()
        }

        /** 旧版 `flushHolding()`。 */
        private fun flushHolding() {
            val pending = holdingDuration
            if (pending <= 0L) return
            samples.add(Sample(lastRecordedX, lastRecordedY, pending, true))
            gestureDuration += pending
            holdingDuration = 0
        }

        /** 旧版 `addSample()`（含覆盖分支）。 */
        private fun addSample(x: Int, y: Int, duration: Long) {
            if (moveCount >= MAX_POINTS) {
                val lastMove = samples.lastOrNull { !it.isPause }
                if (lastMove != null) {
                    lastMove.x = x
                    lastMove.y = y
                    lastMove.duration += duration
                } else {
                    samples.add(Sample(x, y, duration, false))
                    moveCount++
                }
            } else {
                samples.add(Sample(x, y, duration, false))
                moveCount++
            }
            gestureDuration += duration
        }

        /** 旧版 `commitMove()`。 */
        private fun commitMove(x: Int, y: Int, duration: Long) {
            var total = duration
            if (holdingDuration in 1 until STILL_ENTER_MILLIS) {
                total += holdingDuration
                holdingDuration = 0
            } else if (holdingDuration > 0L) {
                flushHolding()
            }
            addSample(x, y, total)
        }

        /** 旧版 `record()`。 */
        private fun record(x: Int, y: Int, t: Long) {
            if (isPaused) return
            val duration = (t - lastEventTimestamp).coerceIn(MIN_STEP_MILLS, MAX_STEP_MILLS)
            lastEventTimestamp = t
            val threshold =
                if (moveCount < MAX_POINTS) MIN_DISTANCE_PX else DECIMATE_DISTANCE_PX
            if (kotlin.math.hypot(
                    (x - lastRecordedX).toFloat(),
                    (y - lastRecordedY).toFloat(),
                ) < threshold
            ) {
                holdingDuration += duration
                return
            }
            commitMove(x, y, duration)
            lastRecordedX = x
            lastRecordedY = y
        }

        /** 旧版 `recordRelease()`（**死代码**，见类注释）。 */
        private fun recordRelease(x: Int, y: Int, t: Long) {
            if (isPaused) return
            val duration = (t - lastEventTimestamp).coerceIn(MIN_STEP_MILLS, MAX_STEP_MILLS)
            lastEventTimestamp = t
            if (x == lastRecordedX && y == lastRecordedY) {
                holdingDuration += duration
                return
            }
            commitMove(x, y, duration)
            lastRecordedX = x
            lastRecordedY = y
        }

        /** 旧版手势总时长（`gestureDuration`）。 */
        val duration: Long get() = gestureDuration
    }
}

/**
 * 旧版 `SerializableInputEvent.flattenToString()` 的纯 Kotlin 复刻。
 *
 * 每项 = `x shl 16 | y | (duration shl 32)`，**x 在高 16 位**；
 * 首项 = DOWN 点（duration 恒为 0）；每项后面都跟一个 `;`。
 */
object LegacyFlatten {

    /** 旧版 `SerializableInputEvent.Point.flatten()`。 */
    fun pack(x: Int, y: Int, duration: Long): String {
        return (x.toLong() shl 16 or y.toLong() or (duration shl 32)).toString(16)
    }

    /**
     * 旧版 `flattenToString()` 的等价实现。
     *
     * 旧版的 `PointerGesture` 的第一个 action 是 `PointerPauseAction(startPoint, 0)`，
     * 它在 flatten 时产出「DOWN 点 + duration 0」这一项。所以旧 serial 的**首项**
     * 是 DOWN 点，而 [LegacyRecorderReference.Recorder.samples] 的第一项是**第一个
     * move** —— 两者差一项，本函数负责补上。
     */
    fun encodeSerial(downX: Int, downY: Int, samples: List<LegacyRecorderReference.Sample>): String {
        return buildString {
            append(pack(downX, downY, 0))
            append(';')
            for (sample in samples) {
                append(pack(sample.x, sample.y, sample.duration))
                append(';')
            }
        }
    }
}
