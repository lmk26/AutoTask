/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 「这条多指手势在这个通道上能不能如实回放」（DESIGN.md §D.5）。
 *
 * ## 纯 Kotlin，不碰 `android.*`
 *
 * 判据全部是**静态可算**的（不依赖 `dispatchGesture` 的真实结果），所以能脱离真机
 * 断言。Android 侧只留一层薄壳（`coroutine-ui-automator` 的 `MultiTouchCapability`）：
 * `Build.VERSION.SDK_INT` 与 `GestureDescription.getMaxStrokeCount()` 由它注入。
 *
 * ## 关键判据：**是否同时抬起**，不是「区间数」，也不是「API 版本」
 *
 * - **错开按下可以如实表达**：一次 `GestureDescription` 里每条 stroke 都有自己的
 *   `startTime`，所以「A 在 0ms 按下、B 在 50ms 按下」原样写成 `startTime=0/50`，
 *   一次派发就够（DESIGN.md §D.1）。
 * - **错开抬起才是问题**：某条 stroke 提前结束而另一条还在走时，平台是否会替它发
 *   `ACTION_POINTER_UP` 没有文档保证（§H 的 R1，§D.6 的 E2 待真机验证）。代码上的
 *   等价判据：**每条 stroke 的 `startTime + duration` 是否都等于手势总时长**。
 *
 * ⚠️ 因此**不能**用 `segments().size <= 1`：错开按下会让 `segments()` 变成 2 段
 * （切分点是按下时刻），但它其实是 `Full`。这是本实现与 DESIGN.md §D.5 示例代码的
 * 第一处刻意差异。
 *
 * ## 第二处刻意差异：API 24/25 的分级
 *
 * §D.5 写「API < 26 → Unsupported」，理由是 `continueStroke` 是 API 26 才有的。
 * 但 `Full` 情形根本不需要 `continueStroke`（一次派发搞定），所以在 API 24/25 上把
 * 「同时抬起的多指手势」判成 Unsupported 没有依据。只有 `DegradedExtendedTails`
 * 才真的依赖 API 26。
 */
object ReplayCapability {

    /** `GestureDescription.getMaxStrokeCount()` 取不到时的兜底（AOSP 默认值）。 */
    const val DEFAULT_MAX_STROKES = 10

    /** `Build.VERSION_CODES.O`。硬编码成常量，这样本文件不依赖 `android.os.Build`。 */
    const val ANDROID_O_API_LEVEL = 26

    /**
     * @param apiLevel `Build.VERSION.SDK_INT`；参数化是为了能对 API 24/25/26 做离线断言。
     * @param maxStrokes 一次 `GestureDescription` 最多几条 stroke；默认取 AOSP 默认值，
     *   Android 侧会传入 `GestureDescription.getMaxStrokeCount()` 的运行期值。
     */
    fun canReplay(
        gesture: MultiTouchGesture,
        path: ReplayPath,
        apiLevel: Int,
        maxStrokes: Int = DEFAULT_MAX_STROKES,
    ): ReplaySupport {
        val pointers = gesture.pointers.filter { it.samples.isNotEmpty() }
        // 没有可回放的手指（空手势 / 坏 serial 被宽容解码后为空）。
        if (pointers.isEmpty()) return ReplaySupport.Unsupported
        // 有手指没有采样点 = 无法构造 Path（录制侧不会产出，只有坏 serial 会）。
        if (pointers.size != gesture.pointers.size) return ReplaySupport.Unsupported
        // 超出 stroke 上限：`GestureDescription.Builder.build()` 会抛，挡在前面更清楚。
        if (pointers.size > maxStrokes) return ReplaySupport.Unsupported
        return when (path) {
            // Shizuku / root：逐帧构造 MotionEvent，按下/抬起索引由自己排，无 §D.2 约束。
            ReplayPath.PRIVILEGED -> ReplaySupport.Full
            ReplayPath.A11Y -> a11ySupport(pointers, apiLevel)
        }
    }

    /**
     * 无障碍通道的可行度。
     */
    private fun a11ySupport(pointers: List<PointerTrack>, apiLevel: Int): ReplaySupport {
        val totalDuration = MultiTouchReplayPlanner.totalDurationOf(pointers)
        if (MultiTouchReplayPlanner.hasSimultaneousRelease(pointers, totalDuration)) {
            // 每条 stroke 都在同一时刻结束 → 一次派发即如实还原，无任何语义损失。
            return ReplaySupport.Full
        }
        // 错开抬起：需要「早抬起的手指原地按住」的链式补齐 → 依赖 continueStroke（API 26+）。
        return if (apiLevel >= ANDROID_O_API_LEVEL) {
            ReplaySupport.DegradedExtendedTails
        } else {
            ReplaySupport.Unsupported
        }
    }
}
