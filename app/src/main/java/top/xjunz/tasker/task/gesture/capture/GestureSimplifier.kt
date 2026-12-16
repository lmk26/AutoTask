/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import top.xjunz.tasker.task.gesture.multitouch.MAX_TOTAL_POINTS
import top.xjunz.tasker.task.gesture.multitouch.MIN_POINTS_PER_POINTER

/**
 * 出栈时的统一降采样（DESIGN.md §C.4）。
 *
 * ## 为什么放在出栈而不是录制时
 *
 * 录制期间**一个点都不能丢**（硬约束 2）。旧版在录制时超 `MAX_POINTS=120` 就
 * **覆盖上一个点**（`lastMove.x = x`），把 L 形手势毁成 71.6px 偏差、整圈毁成
 * 508.0px 偏差 —— 形状被彻底毁掉，且用户完全不知情。
 *
 * 新的做法：**先全量录下来，出栈时再统一降采样**，用 RDP（Douglas-Peucker）
 * 在「视觉形状不变」的前提下把点数压进预算。
 *
 * ## 核心不变量
 *
 * 1. **预算内 → 一个点都不动**。总点数 ≤ 预算时完全不简化（`epsilon = 0`）。
 *    这是**单指零回归**的红线：绝大多数手势远小于 512 点，
 *    它们走这条路径 → 输出与 1.6.9.24 逐字节相同。
 * 2. **超预算 → 二分 epsilon**，取**刚好**满足预算的**最小** epsilon。
 *    epsilon 越小保形越好，所以取最小可行值（= 预算内能拿到的最好形状）。
 * 3. **停顿点受保护**。停顿点（`isPause = true`）的坐标与前一点相同，
 *    它在几何上是「零长度段」，RDP 一定会把它丢掉。但停顿是**语义**
 *    （旧格式里靠「坐标重复」隐式表达，新格式里靠 `isPause` 显式表达），
 *    所以 RDP 时**强制保留**所有停顿点。
 * 4. **保形优先于守预算**：若某根手指原始点数已 ≥ [MIN_POINTS_PER_POINTER]
 *    却被 RDP 削到不足下限，且**退到最小 epsilon 仍能守住预算**，就退回最小
 *    epsilon（宁可多点也不毁形状）。
 *
 * ## RDP 细节
 *
 * - 距离度量用**点到线段**距离（不是点到直线），否则折返轨迹会被削歪。
 * - 用显式栈迭代，不用递归 —— 8000 点深递归有爆栈风险。
 * - 端点永远保留。
 */
object GestureSimplifier {

    /**
     * 最小 epsilon（像素）。
     *
     * **不得高于 1.0**（DESIGN.md §G 阶段 2 验收 ⑥）：
     * 1.0px 是「肉眼不可见」的保形门槛。再大的话细小的拐角会被抹平。
     */
    const val RDP_MIN_EPSILON_PX = 0.5

    /**
     * 最大 epsilon（像素）。
     *
     * 上界的作用是给二分一个终点：epsilon 大到一定程度，
     * 每条轨迹只剩首尾两点，总点数必然 ≤ 预算。
     */
    const val RDP_MAX_EPSILON_PX = 64.0

    /**
     * 二分步数。log2((64-0.5)/0.5) ≈ 7，所以 12 步足够把区间切到亚像素精度。
     */
    const val RDP_SEARCH_STEPS = 12

    /**
     * 一份降采样方案（纯数据，便于测试与报告引用）。
     *
     * @param epsilon 实际使用的 epsilon（像素）
     * @param keep 每条轨迹的保留标记（与 `pointers` 下标一一对应）
     * @param rawTotal 降采样前的总点数
     * @param keptTotal 降采样后的总点数
     * @param overBudget 是否**为了保形而故意超预算**
     * @param fairnessFallback 是否触发了保形回退
     * @param starvedPointers 被削到不足 [MIN_POINTS_PER_POINTER] 的手指（pointerId）
     */
    data class Plan(
        val epsilon: Double,
        val keep: List<BooleanArray>,
        val rawTotal: Int,
        val keptTotal: Int,
        val overBudget: Boolean,
        val fairnessFallback: Boolean,
        val starvedPointers: List<Int>,
    )

    /**
     * 降采样入口。
     *
     * @param gesture 原始手势
     * @param budget 总点数上限
     */
    fun simplify(gesture: CapturedGesture, budget: Int = MAX_TOTAL_POINTS): CapturedGesture {
        val plan = plan(gesture.pointers, budget)
        if (plan.keptTotal == plan.rawTotal) {
            // 一个点都没动 → 原样返回（连对象都不重建，保证单指零回归逐字节相同）。
            return gesture
        }
        val pointers = gesture.pointers.mapIndexed { index, pointer ->
            val mask = plan.keep[index]
            pointer.copy(samples = pointer.samples.filterIndexed { i, _ -> mask[i] })
        }
        return CapturedGesture(pointers)
    }

    /**
     * 计算降采样方案（不落盘，纯函数 → 好测）。
     *
     * 算法与 DESIGN.md §C.4 的 `simplifyAllTracks` 对应：
     * 1. 每条 track 独立 RDP，共享一个 epsilon；
     * 2. 二分找「总量 ≤ 预算」的最小 epsilon；
     * 3. 公平性回退：任何一指被削到 < [MIN_POINTS_PER_POINTER] 且它原本够多
     *    → 退回最细 epsilon（**但只有退回后仍守得住预算时才退**，见 kdoc）。
     */
    fun plan(pointers: List<CapturedPointer>, budget: Int = MAX_TOTAL_POINTS): Plan {
        val rawTotal = pointers.sumOf { it.samples.size }
        // 预算内 → 完全不简化（单指零回归的红线路径）。
        if (rawTotal <= budget) {
            return Plan(
                epsilon = 0.0,
                keep = pointers.map { BooleanArray(it.samples.size) { true } },
                rawTotal = rawTotal,
                keptTotal = rawTotal,
                overBudget = false,
                fairnessFallback = false,
                starvedPointers = emptyList(),
            )
        }
        // --- 1) 二分 epsilon -------------------------------------------------
        var lo = RDP_MIN_EPSILON_PX
        var hi = RDP_MAX_EPSILON_PX
        var best = planAt(pointers, hi)
        if (best.keptTotal > budget) {
            // 连最大 epsilon 都超预算 —— 理论上不可能（此时每条轨迹只剩首尾两点 +
            // 受保护的停顿点）。真出现了就按「兜底：极长手势接受超预算」处理。
            return best.copy(overBudget = true)
        }
        repeat(RDP_SEARCH_STEPS) {
            val mid = (lo + hi) / 2.0
            val candidate = planAt(pointers, mid)
            if (candidate.keptTotal <= budget) {
                best = candidate
                hi = mid
            } else {
                lo = mid
            }
        }
        // --- 2) 公平性回退 ---------------------------------------------------
        val starved = starvedPointers(pointers, best)
        if (starved.isNotEmpty()) {
            val minimal = planAt(pointers, RDP_MIN_EPSILON_PX)
            // ⚠️ 与 DESIGN.md §C.4 的代码片段有一处**刻意**的收紧：
            // 设计文档写的是「退回最细 epsilon，宁可超体积」。实测发现这会引入
            // 一个**假公平**：一条**直线**轨迹的 RDP 在任何 epsilon 下都只剩 2 点，
            // 它的 raw ≥ 8 所以会被判「饿死」，于是回退到最小 epsilon —— 但最小
            // epsilon 对它也一样是 2 点，回退**什么也没改善**，却可能把总量顶过
            // 预算（另一根圆弧轨迹被无谓地压扁）。
            // 所以：**只有当退回最小 epsilon 之后仍然守得住预算时才回退**。
            // 回退后仍守不住的 → 保留守预算的方案，并在 Plan 里如实记录
            // [starvedPointers]（报告里可查，不静默）。
            if (minimal.keptTotal <= budget) {
                return minimal.copy(
                    overBudget = false,
                    fairnessFallback = true,
                    starvedPointers = starved,
                )
            }
        }
        return best.copy(
            overBudget = best.keptTotal > budget,
            starvedPointers = starved,
        )
    }

    /** 找出「原始点数够多、却被削到不足 [MIN_POINTS_PER_POINTER]」的手指。 */
    private fun starvedPointers(pointers: List<CapturedPointer>, plan: Plan): List<Int> {
        return pointers.indices.mapNotNull { index ->
            val raw = pointers[index].samples.size
            val kept = plan.keep[index].count { it }
            if (raw >= MIN_POINTS_PER_POINTER && kept < MIN_POINTS_PER_POINTER) {
                pointers[index].pointerId
            } else {
                null
            }
        }
    }

    /**
     * 用给定 epsilon 做一次纯 RDP（不含公平性判断）。
     */
    private fun planAt(pointers: List<CapturedPointer>, epsilon: Double): Plan {
        val keep = pointers.map { rdpKeep(it.samples, epsilon) }
        return Plan(
            epsilon = epsilon,
            keep = keep,
            rawTotal = pointers.sumOf { it.samples.size },
            keptTotal = keep.sumOf { it.count { flag -> flag } },
            overBudget = false,
            fairnessFallback = false,
            starvedPointers = emptyList(),
        )
    }

    /**
     * 对一条轨迹做 RDP，返回「保留标记」数组。
     *
     * @param epsilon 简化容差（像素）。0 表示不简化。
     */
    fun rdpKeep(samples: List<CapturedSample>, epsilon: Double): BooleanArray {
        val n = samples.size
        val keep = BooleanArray(n)
        if (n == 0) return keep
        keep[0] = true
        if (n == 1) return keep
        keep[n - 1] = true
        // 停顿点受保护：它是语义（零长度段），RDP 在几何上一定会丢掉它。
        for (i in 0 until n) {
            if (samples[i].isPause) keep[i] = true
        }
        if (epsilon <= 0.0) {
            for (i in 1 until n - 1) keep[i] = true
            return keep
        }
        // 显式栈：栈里存「待判定区间 [first, last]」。
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val (first, last) = stack.removeLast()
            if (last <= first + 1) continue
            var maxDist = -1.0
            var maxIndex = -1
            for (i in first + 1 until last) {
                if (keep[i]) continue
                val d = pointToSegmentDistance(samples[i], samples[first], samples[last])
                if (d > maxDist) {
                    maxDist = d
                    maxIndex = i
                }
            }
            if (maxIndex >= 0 && maxDist > epsilon) {
                keep[maxIndex] = true
                stack.addLast(intArrayOf(first, maxIndex))
                stack.addLast(intArrayOf(maxIndex, last))
            }
        }
        return keep
    }

    /**
     * 点 [p] 到线段 [a]-[b] 的距离（像素）。
     */
    fun pointToSegmentDistance(p: CapturedSample, a: CapturedSample, b: CapturedSample): Double {
        val dx = (b.x - a.x).toDouble()
        val dy = (b.y - a.y).toDouble()
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-9) {
            // 退化线段 → 点到点距离。
            return pointDistance(p, a)
        }
        var t = ((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq
        t = maxOf(0.0, minOf(1.0, t))
        val ex = p.x - (a.x + t * dx)
        val ey = p.y - (a.y + t * dy)
        return kotlin.math.sqrt(ex * ex + ey * ey)
    }

    /** 两点距离。 */
    fun pointDistance(a: CapturedSample, b: CapturedSample): Double {
        val dx = (a.x - b.x).toDouble()
        val dy = (a.y - b.y).toDouble()
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /**
     * 单侧 Hausdorff 距离：被删掉的点到「保留点折线」的最大距离。
     *
     * 保留点本身距离为 0，所以这个值就是整条轨迹的保形误差上界。
     */
    fun maxDeviation(samples: List<CapturedSample>, keep: BooleanArray): Double {
        if (samples.size < 2) return 0.0
        val kept = samples.filterIndexed { index, _ -> keep.getOrElse(index) { false } }
        if (kept.size < 2) return 0.0
        var worst = 0.0
        for (i in samples.indices) {
            if (keep.getOrElse(i) { false }) continue
            var best = Double.MAX_VALUE
            for (k in 0 until kept.size - 1) {
                val d = pointToSegmentDistance(samples[i], kept[k], kept[k + 1])
                if (d < best) best = d
            }
            if (best > worst) worst = best
        }
        return worst
    }
}
