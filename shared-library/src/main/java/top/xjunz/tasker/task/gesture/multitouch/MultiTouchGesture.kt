/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 全手势所有指针的 move 采样点总数上限（RDP 之后）。
 *
 * 来源：DESIGN.md §A.3「定稿数值」。
 * 阶段 1 只放常量，真正的采样/降采样在阶段 2（录制侧）实现。
 */
const val MAX_TOTAL_POINTS = 512

/**
 * 单指最少保留点数：低于这个数就说明该指几乎没有形状，RDP 应放宽总预算。
 *
 * 来源：DESIGN.md §A.3。
 */
const val MIN_POINTS_PER_POINTER = 8

/**
 * 录制时原始点总数硬上限（进 RDP 之前），内存与 CPU 兜底。
 *
 * 来源：DESIGN.md §A.3。
 */
const val RAW_MAX_TOTAL_POINTS = 8192

/**
 * 手势内统一相对时间轴上的一个采样点。
 *
 * 时间轴语义（DESIGN.md §A.1「改动一」）：
 * - `t` 是**相对手势起点**（第一根手指 DOWN 的那一刻）的毫秒数，`t = 0` 即手势起点。
 * - 整个手势**共用一条时间轴**（不是每指各自从 0 开始），这样回放端才能把它
 *   映射成 `StrokeDescription(startTime = t_down, duration = t_up - t_down)`，
 *   也能表达「手指错开按下」和「两指同时移动」。
 *
 * ⚠️ 不要用 `MotionEvent.eventTime` 的绝对值（`SystemClock.uptimeMillis()` 域的几十亿量级）：
 * 那会溢出本编解码器的 16/32 位布局，而且重启归零、没有跨设备意义。
 *
 * @param x 屏幕横坐标，有效范围 0..65535（编解码时按 16 位截断）
 * @param y 屏幕纵坐标，有效范围 0..65535（编解码时按 16 位截断）
 * @param t 相对手势起点的毫秒数，>= 0，同一根手指内单调不减
 */
data class Sample(val x: Int, val y: Int, val t: Long)

/**
 * 一根手指在整个手势期间的生命周期。
 *
 * `downTime` / `upTime` 必须显式存（DESIGN.md §A.1「改动二」）：`samples` 为空列表时
 * （只按下不移动的「单点触摸」），光靠 `samples` 推不出这根手指按了多久——而那正是
 * 「两指轻点」这类手势的全部内容。
 *
 * @param pointerId 录制时的 pointerId，仅用于稳定标识与预览配色，回放不依赖它连续
 * @param downTime 该指按下的时刻（统一时间轴，ms）
 * @param upTime 该指抬起的时刻（统一时间轴，ms）；进行中为 null
 * @param samples 按 t 单调不减排序；首点 t == downTime，末点 t == upTime（抬起时）
 */
data class PointerTrack(
    val pointerId: Int,
    val downTime: Long,
    val upTime: Long?,
    val samples: List<Sample>,
) {

    /**
     * 这根手指抬起（或仍在进行）的时刻。
     */
    val endTime: Long
        get() = upTime ?: samples.lastOrNull()?.t ?: downTime

    /**
     * 这根手指在场的时长（毫秒）。
     */
    val lifetime: Long
        get() = endTime - downTime

    /**
     * 时刻 [time] 这根手指是否在场。
     *
     * 仍在进行（`upTime == null`）的手指视为一直存在到手势结束。
     */
    fun isActiveAt(time: Long): Boolean =
        downTime <= time && (upTime == null || time < upTime)
}

/**
 * 一道手势里的一段时间区间，区间内「在场的手指集合」不变。
 *
 * 区间边界 = 某根手指按下或抬起的时刻。
 */
data class Segment(
    val startTime: Long,
    val endTime: Long,
    val active: List<PointerTrack>,
) {
    val duration: Long get() = endTime - startTime
}

/**
 * 一道（可能是多指的）手势。
 *
 * ⚠️ 本类型是**纯 Kotlin**（不依赖 android.*，也不依赖 kotlinx.serialization），
 * 这样它既能被录制侧（:app）使用，也能被回放侧（:coroutine-ui-automator）使用，
 * 并且可以脱离 Gradle 单独编译 + 跑单测。
 *
 * @param pointers 按 downTime 升序；至少 1 条
 */
data class MultiTouchGesture(
    val pointers: List<PointerTrack>,
) {

    /**
     * 手势总时长（ms）：最后一个抬起时刻。没有 upTime 时退化用末点 t / downTime。
     */
    val duration: Long
        get() = pointers.maxOfOrNull { it.endTime } ?: 0

    /**
     * 手势里出现过几根手指（>1 只说明是「多指手势记录」，不等于「同时多指」）。
     */
    val isMultiPointer: Boolean
        get() = pointers.size > 1

    /**
     * **同时在场**的最大手指数。
     *
     * 语义（DESIGN.md §A.2）：按区间重叠判定，
     * 「接力」式的两指（前一指恰好在后一指按下时抬起）**不算**多指 —— maxConcurrentPointers == 1。
     * 这样「接力」手势在旧版 App 上可以无损还原（§F.4 的降级规则第 1 条）。
     */
    val maxConcurrentPointers: Int
        get() = maxConcurrent(pointers)

    /**
     * 把手势切成若干「在场手指集合不变」的区间。
     *
     * 切分点 = 每根手指按下 / 抬起的时刻。
     *
     * ⚠️ 与 DESIGN.md §D.2 的措辞（「当 maxConcurrentPointers 变化时切分」）略有出入：
     * 本实现按**在场指针集合**切分，比「并发数变化」更细。理由是接力场景
     * （A 在 100ms 抬起、B 在 100ms 放下）并发数始终是 1，但指针集合变了；
     * 若不切段，回放端会把两根手指当成同时在场。详见 REPORT.md「取舍与理由」。
     *
     * 两个相邻区间之间没有空档（区间首尾相接，覆盖 [0, duration]）；
     * 若手势中间有空档（所有手指都抬起过），会出现 `active` 为空的区间。
     */
    fun segments(): List<Segment> {
        if (pointers.isEmpty()) return emptyList()
        // 0 is the gesture origin: before the first finger goes down there is nothing to play.
        val boundaries = sortedSetOf(0L)
        pointers.forEach {
            boundaries.add(it.downTime)
            it.upTime?.let { up -> boundaries.add(up) }
        }
        val times = boundaries.toList()
        val result = ArrayList<Segment>(times.size)
        for (i in times.indices) {
            val start = times[i]
            val end = if (i + 1 < times.size) times[i + 1] else duration
            if (end <= start) continue
            val active = pointers.filter { it.isActiveAt(start) }
            result.add(Segment(start, end, active))
        }
        return result
    }

    companion object {

        /**
         * 扫描所有 `[downTime, upTime]` 区间的**最大重叠数**。
         *
         * 同一时刻先处理 `-1` 再处理 `+1`，避免「接力触碰」被误判成同时在场：
         * A 在 200ms 抬起、B 在 200ms 放下 → 区间不重叠 → 结果为 1。
         *
         * 尚未抬起的手指（`upTime == null`）按「一直存在」处理（终点取 Long.MAX_VALUE）。
         */
        fun maxConcurrent(pointers: List<PointerTrack>): Int {
            if (pointers.isEmpty()) return 0
            val events = ArrayList<Pair<Long, Int>>(pointers.size * 2)
            for (p in pointers) {
                events.add(p.downTime to +1)
                events.add((p.upTime ?: Long.MAX_VALUE) to -1)
            }
            // 同一时刻先 -1 后 +1
            events.sortWith(compareBy({ it.first }, { it.second }))
            var current = 0
            var max = 0
            for ((_, delta) in events) {
                current += delta
                if (current > max) max = current
            }
            return max
        }
    }
}
