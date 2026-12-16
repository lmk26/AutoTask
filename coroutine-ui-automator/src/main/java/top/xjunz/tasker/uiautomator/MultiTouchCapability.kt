/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.uiautomator

import android.accessibilityservice.GestureDescription
import android.os.Build
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.ReplayCapability
import top.xjunz.tasker.task.gesture.multitouch.ReplayPath
import top.xjunz.tasker.task.gesture.multitouch.ReplaySupport

/**
 * 能力分级的 **Android 薄壳**：把运行期才知道的两个事实喂给纯 Kotlin 的
 * [ReplayCapability]，判定逻辑本身一行都不在这里。
 *
 * 这两个事实为什么只能在这里拿：
 * - `Build.VERSION.SDK_INT`：`continueStroke` 是 API 26 才有的
 * - `GestureDescription.getMaxStrokeCount()`：DESIGN.md §D.3 要求**运行期读取**而非
 *   硬编码（AOSP 默认 10，个别厂商改过）
 */
object MultiTouchCapability {

    /** 本机一次 `GestureDescription` 最多几条 stroke（= 最多几根手指）。 */
    fun maxStrokes(): Int = try {
        GestureDescription.getMaxStrokeCount()
    } catch (t: Throwable) {
        // 能力判定不该因为读不到上限就让回放炸掉。
        ReplayCapability.DEFAULT_MAX_STROKES
    }

    fun canReplay(gesture: MultiTouchGesture, path: ReplayPath): ReplaySupport =
        ReplayCapability.canReplay(
            gesture = gesture,
            path = path,
            apiLevel = Build.VERSION.SDK_INT,
            maxStrokes = maxStrokes(),
        )
}
