/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import top.xjunz.tasker.task.gesture.multitouch.GestureCodec
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.PointerTrack

/**
 * 新采集结果 ↔ 旧格式 `serial` 的转换（阶段 1 的 `GestureCodec` 提供了位级原语）。
 *
 * ## 位序（最容易搞错的地方）
 *
 * | 格式 | x | y | 时间 |
 * |---|---|---|---|
 * | **旧格式** | **高 16 位** | 低 16 位 | duration 占高 32 位（**增量**） |
 * | **新格式 `m1:`** | **低 16 位** | 次 16 位 | t 占高 32 位（**绝对**） |
 *
 * 旧格式的 `serial` 是 `;` 分隔的十六进制，每项 = `x shl 16 | y | (duration shl 32)`，
 * **首项 = DOWN 点（duration 恒为 0）**，后续每项 = 一个 move 的终点，
 * 其 duration 是**相对上一个点的增量**。旧 serial **以 `;` 结尾**。
 *
 * ## 停顿在旧格式里是「隐式」的
 *
 * 旧版 `getGesture()` 反序列化时**一律**用 `moveWithDuration` 还原，
 * 所以「停顿」和「移动到同一坐标」在旧格式里**字节相同**、回放行为也相同
 * （都是「原地不动 d 毫秒」）。因此降级编码时**不需要**为停顿做特殊处理：
 * 把停顿点当成普通的「同坐标移动」写出去，回放效果与 1.6.9.24 一致。
 */
object CapturedGestureCodec {

    /**
     * 单指手势 → 旧格式 `serial`（**逐字节对齐 1.6.9.24 的 `flattenToString()`**）。
     *
     * @throws IllegalArgumentException 当该手指没有采样点时
     */
    fun encodeLegacy(pointer: CapturedPointer): String {
        require(pointer.samples.isNotEmpty()) { "pointer ${pointer.pointerId} has no samples" }
        return buildString {
            var previousT = pointer.samples.first().t
            append(GestureCodec.packLegacy(pointer.samples.first().x, pointer.samples.first().y, 0))
            append(';')
            for (sample in pointer.samples.drop(1)) {
                append(GestureCodec.packLegacy(sample.x, sample.y, sample.t - previousT))
                append(';')
                previousT = sample.t
            }
        }
    }

    /**
     * 整道手势 → 旧格式 `serial`。
     *
     * 多指时取**最早按下**的那根（= 1.6.9.24 的 `pointerIndex == 0` 语义）。
     *
     * ⚠️ **本阶段不接这个出口**：多指手势降级成旧格式是**阶段 5（导出格式选择）**
     * 的事（DESIGN.md §F.4）。本函数先落地并测通，阶段 5 直接复用。
     */
    fun encodeLegacy(gesture: CapturedGesture): String {
        val primary = gesture.primaryPointer() ?: return ""
        return encodeLegacy(primary)
    }

    /**
     * 整道手势 → **`m1:` 新格式** serial（阶段 3 的落盘入口）。
     *
     * 委托给阶段 1 定稿的 `GestureCodec.encode()`（**不得在本阶段重写**：`m1:`
     * 的位序、分隔符、十六进制大小写全由它负责，golden 串在
     * `GestureCodecAssertions.kt` 里钉着）。
     *
     * ## 时间轴口径（最容易错的一步）
     *
     * [CapturedPointer.downTime] / [CapturedPointer.upTime] 已经和采样点 `t`
     * **共用同一条统一时间轴**（`GestureCaptureSession` 保证：第一根手指按下时
     * clock = 0）。所以这里**不需要**再做任何平移 —— 一旦平移，`downTime` 与
     * `samples[0].t` 就会不再相等，回放端的 `startTime` 便会整体偏移。
     *
     * ## 唯一的整形：`downTime` 必须 ≤ 首点 t
     *
     * `PointerTrack` 的约定是「首点 t == downTime」。采集侧恒成立；但若将来有别的
     * 来源喂进不自洽的数据，`StrokeDescription` 会算出负时长而抛异常。这里做一次
     * 夹取，代价为零，收益是编码器永不产出会让回放炸的串。
     *
     * @throws IllegalArgumentException 当手势为空或某指没有采样点时（与
     *   `GestureCodec.encode` 一致）
     */
    fun encodeMulti(gesture: CapturedGesture): String {
        require(gesture.pointers.isNotEmpty()) { "cannot encode an empty gesture" }
        val gestureModel: MultiTouchGesture = gesture.toMultiTouchGesture().normalized()
        return GestureCodec.encode(gestureModel)
    }

    /**
     * 让 `downTime ≤ 首点 t ≤ 末点 t ≤ upTime` 全部自洽（不改变任何坐标）。
     */
    private fun MultiTouchGesture.normalized(): MultiTouchGesture = MultiTouchGesture(
        pointers.map { track ->
            val firstT = track.samples.firstOrNull()?.t ?: track.downTime
            val lastT = track.samples.lastOrNull()?.t ?: track.downTime
            var downTime = minOf(track.downTime, firstT)
            var upTime = track.upTime
            if (upTime != null && upTime < lastT) upTime = lastT
            if (upTime != null && upTime < downTime) downTime = upTime
            if (downTime < 0L) downTime = 0L
            track.copy(downTime = downTime, upTime = upTime)
        }
    )

    /**
     * 旧格式 `serial` → 新的采集结果（**迁移**，旧任务的生命线）。
     *
     * 委托给阶段 1 的 `GestureCodec.decodeLegacy()`（**不得在本阶段重写**，
     * 那是阶段 1 定稿并测过的位级实现）。
     *
     * 迁移出来的采样点**没有 `isPause` 标记** —— 旧格式表达不了停顿，
     * 「停顿」在旧格式里隐式地表现为「坐标与前一点相同」。
     */
    fun decodeLegacy(serial: String): CapturedGesture {
        val gesture: MultiTouchGesture = GestureCodec.decodeLegacy(serial)
        return CapturedGesture(gesture.pointers.map { it.toCapturedPointer() })
    }

    /** 共享模型 → 采集结果。 */
    private fun PointerTrack.toCapturedPointer(): CapturedPointer {
        return CapturedPointer(
            pointerId = pointerId,
            downTime = downTime,
            upTime = upTime,
            samples = samples.mapIndexed { index, sample ->
                // 旧格式里「坐标与前一点相同」= 停顿。
                val isPause = index > 0 &&
                        sample.x == samples[index - 1].x &&
                        sample.y == samples[index - 1].y
                CapturedSample(sample.x, sample.y, sample.t, isPause)
            },
        )
    }
}
