/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.PointerTrack
import top.xjunz.tasker.task.gesture.multitouch.Sample

/**
 * 采集到的原始采样点（**应用层**，比阶段 1 的共享模型多一个 `isPause`）。
 *
 * ## 为什么多这一层，而不是直接用共享模型
 *
 * 阶段 1 的共享模型 [Sample] 只有 `(x, y, t)` —— **没有「停顿」的标记**。
 * 这不是遗漏，而是**旧格式本身表达不了停顿**：
 *
 * - 旧版 `SerializableInputEvent.flattenToString()` 把每个动作写成
 *   `x shl 16 | y | (duration shl 32)`，**停顿动作的 end 点 = start 点**，
 *   与「移动到同一坐标」写出来的字节**完全一样**；
 * - 旧版 `getGesture()` 反序列化时**一律**按 `moveWithDuration` 还原，
 *   连停顿也会被还原成「原地不动 d 毫秒的移动」。
 *
 * 所以：**「停顿」这个语义在旧的序列化格式里是不存在的**，只在**内存里的
 * `PointerGesture`** 中存在（`PointerPauseAction` 的 `start === end`）。
 * 而这个内存形态有一个真实用途 —— **录完立刻自检回放**
 * （`GestureGenerator.buildStrokeSegments()` 用 `start === end` 区分停顿与移动，
 * 停顿会另起一段 stroke，混进路径里会让回放「一边走一边停」变成「一直走」）。
 *
 * 于是本阶段需要同时持有两种形态：
 *
 * | 用途 | 用哪个 | 理由 |
 * |---|---|---|
 * | 立刻自检回放（内存 `PointerGesture`） | [CapturedSample]（带 `isPause`） | 停顿必须可辨，否则回放轨迹变形 |
 * | 落盘 / `m1:` 新格式 | [Sample]（共享模型） | 旧格式表达不了停顿；新格式由阶段 3 定义 |
 *
 * ## 不变量：坐标与前一个采样点相同的采样点，必然是停顿
 *
 * 采集时有 3px 的噪声门限（`MIN_DISTANCE_PX`），所以**永远不会**产出一个
 * 与前一点坐标完全相同的**移动**点。于是「坐标重复」⟺「停顿」。
 * 这条不变量让降采样前后都能无歧义地还原停顿。
 */
data class CapturedSample(
    val x: Int,
    val y: Int,
    /** 统一时间轴上的绝对时刻（ms），手势起点为 0。 */
    val t: Long,
    /** 这是不是一个「停顿」（手指停住不动）。 */
    val isPause: Boolean,
) {
    /** 这个采样点占用的时长（相对前一个采样点的增量）。 */
    fun durationSince(previousT: Long): Long = t - previousT
}

/**
 * 一根手指的采集结果。
 *
 * 与共享模型 [PointerTrack] 的差别：多一个 `isPause` 标记，且**不进入**共享模型的
 * 序列化格式（共享模型由阶段 1 定稿，本阶段不得修改）。
 */
data class CapturedPointer(
    val pointerId: Int,
    /** 按下时刻（统一时间轴，ms）。 */
    val downTime: Long,
    /** 抬起时刻；未抬起为 null。 */
    val upTime: Long?,
    /** 按 t 单调不减排列的采样点；首点是按下点。 */
    val samples: List<CapturedSample>,
) {
    /** 结束时刻（未抬起则退化为末点 t / downTime）。 */
    val endTime: Long
        get() = upTime ?: samples.lastOrNull()?.t ?: downTime

    /** 在场时长（ms）。 */
    val lifetime: Long
        get() = endTime - downTime

    /** 转成阶段 1 的共享模型（丢掉 `isPause` 标记）。 */
    fun toPointerTrack(): PointerTrack = PointerTrack(
        pointerId = pointerId,
        downTime = downTime,
        upTime = upTime,
        samples = samples.map { Sample(it.x, it.y, it.t) },
    )
}

/**
 * 一次录制的完整结果。
 */
data class CapturedGesture(
    /** 按 downTime 升序；至少 1 条。 */
    val pointers: List<CapturedPointer>,
) {
    /** 手势总时长（ms）。 */
    val duration: Long
        get() = pointers.maxOfOrNull { it.endTime } ?: 0L

    /** 转成阶段 1 的共享模型（`m1:` 格式的输入）。 */
    fun toMultiTouchGesture(): MultiTouchGesture =
        MultiTouchGesture(pointers.map { it.toPointerTrack() })

    /**
     * 「同时在场」的最大手指数（区间重叠语义）。
     *
     * 委托给共享模型的实现（阶段 1 已定稿，本阶段不改）。
     */
    val maxConcurrentPointers: Int
        get() = MultiTouchGesture.maxConcurrent(pointers.map { it.toPointerTrack() })

    /**
     * 这个手势是不是「**真正**多指」—— 同一时刻有 **≥ 2 根**手指在场。
     *
     * ## 为什么不能用 `pointers.size > 1`
     *
     * 「出现过几根手指」与「同时在场几根手指」是两个不同的概念。
     * 「接力」手势（先按 A 滑动抬指，再按 B 滑动）出现过 2 根手指，但两段
     * 生命周期**不重叠** → 同一时刻从来只有 1 根手指 → **不是多指手势**，
     * 可以无损降级成旧版的单指导出（DESIGN.md §L4 的选项 A）。
     *
     * 而共享模型的 `isMultiPointer` 是「出现过的指针数 > 1」（它自己
     * 的 kdoc 也写明了「不等于同时多指」），所以**不能**拿它做这个判定。
     * 导出/降级/提示一律用本属性。
     */
    val isMultiPointerGesture: Boolean
        get() = maxConcurrentPointers > 1

    /**
     * 取「生命周期最长」的那根手指（并列取 downTime 更早的）。
     *
     * 委托给共享模型（阶段 1 的 `pickLongestLivedPointer`，本阶段不改）。
     */
    fun longestLivedPointer(): CapturedPointer? {
        val track = top.xjunz.tasker.task.gesture.multitouch.GestureCodec
            .pickLongestLivedPointer(pointers.map { it.toPointerTrack() })
        return track?.let { wanted ->
            pointers.firstOrNull { it.pointerId == wanted.pointerId }
        }
    }

    /**
     * 取「最早按下」的那根手指（并列取 pointerId 更小的）。
     *
     * ⚠️ 这是**降级到旧格式**时用的主指：1.6.9.24 只跟踪 `pointerIndex == 0`，
     * 而 `pointerIndex == 0` 就是**最早按下的那根手指**（Android 的 pointer 数组
     * 按「出现的先后」排位）。所以要复刻旧版行为，主指必须按 downTime 选，
     * **不能**按生命周期选（那是 §F.4 导出降级用的规则，两条规则用途不同）。
     */
    fun primaryPointer(): CapturedPointer? =
        pointers.minWithOrNull(compareBy({ it.downTime }, { it.pointerId }))
}
