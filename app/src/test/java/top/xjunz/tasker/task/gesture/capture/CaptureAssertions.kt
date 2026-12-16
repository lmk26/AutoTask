/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import top.xjunz.tasker.task.gesture.multitouch.GestureCodec
import top.xjunz.tasker.task.gesture.multitouch.MAX_TOTAL_POINTS
import top.xjunz.tasker.task.gesture.multitouch.MIN_POINTS_PER_POINTER
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture

/**
 * 阶段 2（录制侧重写）的**唯一断言源**。
 *
 * ## 为什么不直接把断言写在 JUnit 测试里
 *
 * 本工程的 kapt 在 UnitTest 变体上是坏的（`friendPathsSet` 求值失败），
 * `gradlew :app:testReleaseUnitTest` 跑不起来。所以断言必须能被
 * **独立编译、独立运行**：
 *
 * - 本文件 = 断言逻辑（纯 Kotlin，无 JUnit 依赖、无 `android.*` 依赖）
 * - `GestureCaptureTest.kt` = JUnit 包装（按前缀分组）
 * - `analysis-20261205-multitouch-stage2/harness/CaptureSelfCheck.kt` = 独立 main() 驱动
 *
 * 三者共用同一份断言 → 不会出现「单测过了但独立 harness 挂了」的双轨漂移。
 *
 * ## 断言分组
 *
 * | 前缀 | 覆盖的东西 |
 * |---|---|
 * | `differential.` | **单指零回归**：与 1.6.9.24 的逐字节等价（硬约束 3） |
 * | `capture.` | 多指采集：pointerId 稳定性、区间重叠语义、永不丢点 |
 * | `simplify.` | 出栈 RDP：预算、保形、停顿保护 |
 * | `legacy-codec.` | 旧格式编解码的位序（x 在高 16 位） |
 * | `translation.` | `MotionEvent` → `TouchObservation` 的翻译语义 |
 * | `fault.` | 非法输入 / 边界 |
 */
object CaptureChecks {

    /** 一个断言用例。[body] 失败时抛 [AssertionError]。 */
    class Check(val name: String, val body: () -> Unit)

    // ------------------------------------------------------------------ 断言小工具

    private fun assertTrue(message: String, condition: Boolean) {
        if (!condition) throw AssertionError(message)
    }

    private fun assertFalse(message: String, condition: Boolean) {
        if (condition) throw AssertionError(message)
    }

    private fun <T> assertEquals(message: String, expected: T, actual: T) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected> but was <$actual>")
        }
    }

    private fun assertNull(message: String, actual: Any?) {
        if (actual != null) throw AssertionError("$message: expected null but was <$actual>")
    }

    private fun <T> assertNotNull(message: String, actual: T?): T {
        if (actual == null) throw AssertionError("$message: expected non-null")
        return actual
    }

    // ------------------------------------------------------------------ 差分驱动器

    /**
     * 一次「单指手势脚本」的结果对。
     *
     * @param legacySerial 1.6.9.24 的 `flattenToString()` 等价串
     * @param newSerial 新实现产出的旧格式 `serial`
     * @param legacySamples 旧版的采样点个数
     * @param newSamples 新版的采样点个数（**含 DOWN 点**，所以比旧版多 1）
     * @param legacyDuration 旧版 `gestureDuration`
     * @param newDuration 新版 `legacyDuration`
     */
    data class Differential(
        val legacySerial: String,
        val newSerial: String,
        val legacySamples: Int,
        val newSamples: Int,
        val legacyDuration: Long,
        val newDuration: Long,
    )

    /**
     * 用同一串合成事件跑「旧版算法」与「新实现」，产出可对比的结果。
     *
     * 旧版那一侧是 [LegacyRecorderReference]（1.6.9.24 算法的逐行翻译）；
     * 新那一侧是真正的 [GestureCaptureSession]（工程里的生产代码）。
     *
     * ⚠️ 旧版 `onTouchMove` 的历史点循环是 `getHistoricalX(0, i)`（**pointerIndex 0**），
     * 这里严格照抄 —— 单指场景下 pointerIndex 0 就是那一根手指。
     */
    fun runDifferential(events: List<SyntheticTouchEvent>): Differential {
        // ---------- 旧版 ----------
        val legacy = LegacyRecorderReference.Recorder()
        var legacyDownX = 0
        var legacyDownY = 0
        for (event in events) {
            when (event.actionMasked) {
                TouchActions.DOWN -> {
                    legacyDownX = event.rawXOfFirstPointer.toInt()
                    legacyDownY = event.rawYOfFirstPointer.toInt()
                    legacy.onDown(legacyDownX, legacyDownY, event.eventTime)
                }

                TouchActions.MOVE -> {
                    val offsetX = event.rawXOfFirstPointer - event.viewXAt(0)
                    val offsetY = event.rawYOfFirstPointer - event.viewYAt(0)
                    for (i in 0 until event.historySize) {
                        legacy.onMove(
                            (event.historicalViewXAt(0, i) + offsetX).toInt(),
                            (event.historicalViewYAt(0, i) + offsetY).toInt(),
                            event.historicalTimeAt(i),
                        )
                    }
                    legacy.onMove(
                        event.rawXOfFirstPointer.toInt(),
                        event.rawYOfFirstPointer.toInt(),
                        event.eventTime,
                    )
                }

                TouchActions.UP -> {
                    legacy.onUp(
                        event.rawXOfFirstPointer.toInt(),
                        event.rawYOfFirstPointer.toInt(),
                        event.eventTime,
                    )
                }
            }
        }
        val legacySerial = LegacyFlatten.encodeSerial(legacyDownX, legacyDownY, legacy.samples)

        // ---------- 新实现 ----------
        val session = GestureCaptureSession()
        for (event in events) {
            val observation = TouchEventTranslator.translate(event) ?: continue
            session.onObservation(observation)
        }
        val captured = session.buildRaw()
        val primary = assertNotNull("the capture must have a primary pointer", captured.primaryPointer())
        val newSerial = CapturedGestureCodec.encodeLegacy(primary)

        return Differential(
            legacySerial = legacySerial,
            newSerial = newSerial,
            legacySamples = legacy.samples.size,
            newSamples = primary.samples.size,
            legacyDuration = legacy.duration,
            newDuration = session.legacyDuration,
        )
    }

    // ------------------------------------------------------------------ 脚本生成器

    /** 一根手指的一个点（屏幕绝对坐标 + 时间）。 */
    data class Pt(val x: Int, val y: Int, val t: Long)

    /**
     * 生成一段单指脚本的事件序列。
     *
     * @param points 手指轨迹（第一个点是 DOWN）
     * @param historyPerMove 每个 MOVE 事件带几个历史时间片（0 = 只有当前片）
     */
    fun singlePointerScript(
        points: List<Pt>,
        historyPerMove: Int = 2,
        viewOffsetX: Int = 37,
        viewOffsetY: Int = 91,
    ): List<SyntheticTouchEvent> {
        val events = ArrayList<SyntheticTouchEvent>()
        val down = points.first()
        events.add(
            SyntheticTouchEvent(
                actionMasked = TouchActions.DOWN,
                actionIndex = 0,
                pointerOrder = listOf(0),
                frames = listOf(
                    SyntheticFrame(down.t, mapOf(0 to (down.x to down.y)))
                ),
                viewOffsetX = viewOffsetX,
                viewOffsetY = viewOffsetY,
            )
        )
        for (i in 1 until points.size) {
            val current = points[i]
            // 历史片：从 i-historyPerMove 到 i-1（不足就用现有的）
            val history = ArrayList<SyntheticFrame>()
            for (h in maxOf(1, i - historyPerMove) until i) {
                val p = points[h]
                history.add(SyntheticFrame(p.t, mapOf(0 to (p.x to p.y))))
            }
            history.add(SyntheticFrame(current.t, mapOf(0 to (current.x to current.y))))
            events.add(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.MOVE,
                    actionIndex = 0,
                    pointerOrder = listOf(0),
                    frames = history,
                    viewOffsetX = viewOffsetX,
                    viewOffsetY = viewOffsetY,
                )
            )
        }
        val last = points.last()
        events.add(
            SyntheticTouchEvent(
                actionMasked = TouchActions.UP,
                actionIndex = 0,
                pointerOrder = listOf(0),
                frames = listOf(SyntheticFrame(last.t + 40L, mapOf(0 to (last.x to last.y)))),
                viewOffsetX = viewOffsetX,
                viewOffsetY = viewOffsetY,
            )
        )
        return events
    }

    /** 直线轨迹。 */
    fun straightPoints(count: Int, step: Int = 10, t0: Long = 1000L, dt: Long = 16L): List<Pt> =
        (0 until count).map { Pt(100 + it * step, 200, t0 + it * dt) }

    /** 带抖动的轨迹（相邻点距离 < 3px → 触发旧版的噪声门限）。 */
    fun jitteryPoints(count: Int, t0: Long = 1000L, dt: Long = 16L): List<Pt> =
        (0 until count).map {
            val x = 100 + it * 10 + (it % 2)
            val y = 200 + (it % 3)
            Pt(x, y, t0 + it * dt)
        }

    // ------------------------------------------------------------------ 用例表

    val all: List<Check> = listOf(

        // ---------------- differential：单指零回归 ----------------

        Check("differential.straight-drag-is-byte-identical") {
            val events = singlePointerScript(straightPoints(30))
            val d = runDifferential(events)
            assertEquals(
                "the new serial must be byte for byte the 1.6.9.24 serial",
                d.legacySerial,
                d.newSerial,
            )
            // 采样点数 = 时间片数（84 片），而不是轨迹点数（30）：
            // 旧版 `record()` 对历史片也做距离判断 —— 历史片与「上一个已记录点」
            // 相差 10px ≥ 3px 门限 → 历史片也被记成移动点（旧版的固有行为，
            // 新实现逐字复刻，所以两边 serial 完全一致）。
            assertEquals("the legacy sample count", 83, d.legacySamples)
            assertEquals(
                "the new sample count is the legacy one plus the DOWN point",
                d.legacySamples + 1,
                d.newSamples,
            )
        },

        Check("differential.duration-is-identical") {
            val events = singlePointerScript(straightPoints(30))
            val d = runDifferential(events)
            assertEquals("the gesture duration", d.legacyDuration, d.newDuration)
        },

        Check("differential.noisy-drag-is-byte-identical") {
            // 相邻点距离只有 1~2px → 旧版把它们折进停顿（holding），不产移动点。
            val events = singlePointerScript(jitteryPoints(40))
            val d = runDifferential(events)
            assertEquals(
                "a noisy drag must serialise exactly like 1.6.9.24",
                d.legacySerial,
                d.newSerial,
            )
            assertEquals("the gesture duration", d.legacyDuration, d.newDuration)
        },

        Check("differential.long-still-period-is-byte-identical") {
            // 中间停 200ms（≥ STILL_ENTER_MILLS=40）→ 旧版产出一个显式 pause action。
            val points = ArrayList<Pt>()
            points.addAll(straightPoints(10))
            points.addAll(straightPoints(10, t0 = 1000L + 9 * 16L + 200L))
            val events = singlePointerScript(points)
            val d = runDifferential(events)
            assertEquals(
                "a long still period must serialise exactly like 1.6.9.24",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.short-still-period-is-folded-identically") {
            // 中间停 20ms（< 40）→ 旧版把停顿折进下一个 move 的 duration。
            val points = ArrayList<Pt>()
            points.addAll(straightPoints(10))
            points.addAll(straightPoints(10, t0 = 1000L + 9 * 16L + 20L))
            val events = singlePointerScript(points)
            val d = runDifferential(events)
            assertEquals(
                "a short still period must be folded exactly like 1.6.9.24",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.release-point-is-not-sampled") {
            // 抬手点离最后一点很远 —— 旧版的 recordRelease 是死代码，所以它不该进 serial。
            val points = straightPoints(12)
            val events = ArrayList(singlePointerScript(points))
            // 把 UP 事件挪到很远的地方
            val up = events.last()
            events[events.size - 1] = SyntheticTouchEvent(
                actionMasked = TouchActions.UP,
                actionIndex = 0,
                pointerOrder = listOf(0),
                frames = listOf(
                    SyntheticFrame(
                        up.frames.first().time + 3000L,
                        mapOf(0 to (999 to 888)),
                    )
                ),
                viewOffsetX = 37,
                viewOffsetY = 91,
            )
            val d = runDifferential(events)
            assertEquals(
                "the release point must not become a sample (1.6.9.24 behaviour)",
                d.legacySerial,
                d.newSerial,
            )
            assertFalse(
                "the release coordinate must not appear in the serial",
                d.newSerial.contains(LegacyFlatten.pack(999, 888, 0).removeSuffix(";")),
            )
        },

        Check("differential.step-clamping-is-identical") {
            // 真实间隔 2000ms > MAX_STEP_MILLS=500 → 两边都必须钳到 500。
            val points = listOf(
                Pt(100, 200, 1000L),
                Pt(150, 200, 3000L),
                Pt(200, 200, 3200L),
            )
            val events = singlePointerScript(points)
            val d = runDifferential(events)
            assertEquals(
                "a >500ms gap must be clamped to 500 in both implementations",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.move-without-history-is-identical") {
            val events = singlePointerScript(straightPoints(20), historyPerMove = 0)
            val d = runDifferential(events)
            assertEquals(
                "a MOVE without history must serialise identically",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.long-drag-under-120-moves-is-identical") {
            // 旧版的 120 点预算是按**移动点个数**算的（`moveCount`），而每个 MOVE
            // 事件会贡献 2~3 个移动点（历史片也算）。所以要真的留在 120 以内，
            // 轨迹点数必须比 120 小得多。
            // 这里用 historyPerMove = 0（一个 MOVE 事件 = 一个移动点）走 110 点。
            val events = singlePointerScript(straightPoints(110), historyPerMove = 0)
            val d = runDifferential(events)
            assertTrue(
                "the legacy recorder must stay below its 120 move budget here",
                d.legacySamples < LegacyRecorderReference.MAX_POINTS,
            )
            assertEquals(
                "a drag with <120 moves must be byte identical",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.long-drag-with-history-under-120-moves-is-identical") {
            // 带历史片的长拖动（历史片也算移动点），总移动点仍 < 120。
            val events = singlePointerScript(straightPoints(40))
            val d = runDifferential(events)
            assertTrue(
                "the legacy recorder must stay below its 120 move budget here " +
                    "(legacy samples=${d.legacySamples})",
                d.legacySamples < LegacyRecorderReference.MAX_POINTS,
            )
            assertEquals(
                "a long drag with history must be byte identical",
                d.legacySerial,
                d.newSerial,
            )
        },

        Check("differential.over-120-moves-differs-and-new-one-keeps-more-points") {
            // 已知差异：旧版超 120 个 move 后会**覆盖上一个点**并把门限抬到 12px；
            // 新版录制期间永不丢点（差分在出栈时才做）。
            val events = singlePointerScript(straightPoints(200))
            val d = runDifferential(events)
            assertTrue(
                "the two implementations must differ beyond the 120-move budget",
                d.legacySerial != d.newSerial,
            )
            assertTrue(
                "the new implementation must keep more points than the old one",
                d.newSamples > d.legacySamples,
            )
        },

        Check("differential.no-point-is-dropped-during-recording") {
            val events = singlePointerScript(straightPoints(200), historyPerMove = 0)
            val session = GestureCaptureSession()
            for (event in events) {
                session.onObservation(TouchEventTranslator.translate(event)!!)
            }
            assertEquals(
                "no raw point may be dropped below the 8192 point ceiling",
                0,
                session.droppedRawPoints,
            )
            val raw = session.buildRaw()
            val primary = assertNotNull("primary pointer", raw.primaryPointer())
            // historyPerMove = 0 → 一个 MOVE 事件 = 一个移动点 →
            // 采样点数 = DOWN 点 + 199 个移动点 = 200（= 轨迹点数）。
            assertEquals("every move must survive", 200, primary.samples.size)
            val last = primary.samples.last()
            assertEquals(
                "the last sample must be the last input point",
                100 + 199 * 10,
                last.x,
            )
        },

        // ---------------- capture：多指采集 ----------------

        Check("capture.two-overlapping-fingers-are-multi-pointer") {
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 100, 100, 1000L))
            session.onObservation(pointerDownEvent(1, 300, 300, 1100L))
            session.onObservation(moveEvent(1100L, mapOf(0 to (110 to 100), 1 to (310 to 300))))
            session.onObservation(pointerUpEvent(1, 310, 300, 1200L))
            session.onObservation(upEvent(0, 110, 100, 1300L))
            val captured = session.build()
            assertEquals("two pointers", 2, captured.pointers.size)
            assertEquals("max concurrent pointers", 2, captured.maxConcurrentPointers)
            assertTrue(
                "the gesture must be a multi pointer gesture",
                captured.isMultiPointerGesture,
            )
        },

        Check("capture.relay-is-not-multi-pointer") {
            // 「接力」：前指已抬起，后指才按下 → 区间不重叠 → 不算多指。
            //
            // ⚠️ 这条**必须**在模型层构造：Android 事件流里没有这种序列 ——
            // `ACTION_UP` 意味着**最后一根**手指抬起，整个手势就结束了，
            // 后面再来一根 `ACTION_DOWN` 是**另一个**手势。
            //
            // （真实的「接力」在 Android 里是：手势 A 结束后，用户重新按下，
            //   那已经是两次独立的录制会话 —— 所以采集器**根本采不到**接力。
            //   §L4 的接力语义是给**导入/编辑**已有轨迹用的。）
            val gesture = relayGesture()
            assertEquals("two fingers appeared", 2, gesture.pointers.size)
            assertEquals(
                "the two lifetimes must not overlap",
                1,
                gesture.maxConcurrentPointers,
            )
            assertFalse(
                "a relay gesture must not be classified as multi pointer",
                gesture.isMultiPointerGesture,
            )
        },

        Check("capture.relay-in-the-same-millisecond-is-not-multi-pointer") {
            // ⚠️ 这条**不可能**由 Android 事件产生（ACTION_UP 会结束整个手势），
            // 所以它是对**模型层**的直接构造测试：
            // 「接力」= 两段生命周期**首尾相接、不重叠**。
            //
            // 这正是 §L4 选 A 的场景：接力手势可以在旧版 App 上**无损**还原，
            // 所以判定必须是「区间重叠」而不是「出现过几根手指」。
            val gesture = relayGesture(touching = true)
            val first = assertNotNull("first pointer", gesture.pointers.firstOrNull { it.pointerId == 0 })
            val second = assertNotNull("second pointer", gesture.pointers.firstOrNull { it.pointerId == 1 })
            assertEquals(
                "the second finger goes down at the same millisecond the first one lifts",
                first.upTime,
                second.downTime,
            )
            assertEquals(
                "a relay must not be counted as two fingers at the same time",
                1,
                gesture.maxConcurrentPointers,
            )
            assertFalse(
                "a relay in the same millisecond must not be classified as multi pointer",
                gesture.isMultiPointerGesture,
            )
        },

        Check("capture.multi-pointer-decision-is-not-a-pointer-count") {
            // 「同时在场的指针数」与「出现过的指针数」是两个概念。
            // 接力：出现过 2 根手指，但同时在场从未超过 1 根 → 不是多指手势。
            val gesture = relayGesture()
            assertEquals("two fingers appeared", 2, gesture.pointers.size)
            assertEquals("but never more than one at a time", 1, gesture.maxConcurrentPointers)
            assertFalse(
                "the multi pointer decision must be interval overlap, not a pointer count",
                gesture.isMultiPointerGesture,
            )
            // 共享模型的 `isMultiPointer` 是「出现过几根手指」——
            // 它的 kdoc 明说「不等于同时多指」。导出/降级**不能**用它。
            assertTrue(
                "the shared model's isMultiPointer counts the pointers that appeared",
                gesture.toMultiTouchGesture().isMultiPointer,
            )
        },

        Check("capture.overlapping-fingers-share-the-lifetime-axis") {
            // 两指**真正同时在场**时，生命周期轴必须给出重叠区间。
            //
            // ⚠️ 事件顺序必须符合 Android 语义：非最后一根手指抬起是
            // ACTION_POINTER_UP，ACTION_UP 只在**最后一根**手指抬起时发生。
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 100, 100, 1000L))
            session.onObservation(pointerDownEvent(1, 300, 300, 1050L))
            session.onObservation(pointerUpEvent(0, 100, 100, 1200L))
            session.onObservation(upEvent(1, 300, 300, 1300L))
            val captured = session.build()
            val first = assertNotNull("first pointer", captured.pointers.firstOrNull { it.pointerId == 0 })
            val second = assertNotNull("second pointer", captured.pointers.firstOrNull { it.pointerId == 1 })
            assertEquals("the first finger's down time", 0L, first.downTime)
            assertEquals("the second finger's down time", 50L, second.downTime)
            assertEquals("the first finger's up time", 200L, first.upTime)
            assertEquals("the second finger's up time", 300L, second.upTime)
            assertEquals("two fingers at the same time", 2, captured.maxConcurrentPointers)
            assertTrue(
                "a genuinely overlapping gesture is a multi pointer gesture",
                captured.isMultiPointerGesture,
            )
        },

        Check("capture.pointer-id-is-stable-across-pointer-index-reorder") {
            // 同一根手指在后续事件里换了下标（pointerIndex 会重排）。
            val session = GestureCaptureSession()
            session.onObservation(downEvent(7, 100, 100, 1000L))
            // 第二根手指按下 → 下标 [7, 9]
            session.onObservation(pointerDownEvent(9, 300, 300, 1050L))
            // 第一根手指抬起 → 指针数组变成 [9]
            session.onObservation(pointerUpEvent(7, 100, 100, 1100L))
            val captured = session.build()
            assertEquals("two pointers tracked", 2, captured.pointers.size)
            val seven = assertNotNull(
                "pointer 7 must be tracked",
                captured.pointers.firstOrNull { it.pointerId == 7 },
            )
            val nine = assertNotNull(
                "pointer 9 must be tracked",
                captured.pointers.firstOrNull { it.pointerId == 9 },
            )
            assertEquals("pointer 7 down time", 0L, seven.downTime)
            assertEquals("pointer 9 down time", 50L, nine.downTime)
            assertEquals("pointer 7 up time", 100L, seven.upTime)
        },

        Check("capture.pointer-index-is-not-used-as-an-id") {
            // 第一根手指 pointerId=42，但事件里它的 pointerIndex 可以变。
            val session = GestureCaptureSession()
            session.onObservation(
                TouchEventTranslator.translate(
                    SyntheticTouchEvent(
                    actionMasked = TouchActions.DOWN,
                    actionIndex = 0,
                    pointerOrder = listOf(42),
                        frames = listOf(SyntheticFrame(1000L, mapOf(42 to (10 to 20)))),
                    )
                )!!
            )
            // 第二根手指按下，此时 42 在下标 1
            session.onObservation(
                TouchEventTranslator.translate(
                    SyntheticTouchEvent(
                    actionMasked = TouchActions.POINTER_DOWN,
                    actionIndex = 1,
                    pointerOrder = listOf(42, 43),
                        frames = listOf(
                            SyntheticFrame(1100L, mapOf(42 to (12 to 20), 43 to (30 to 40)))
                        ),
                    )
                )!!
            )
            val captured = session.build()
            assertEquals("two pointers", 2, captured.pointers.size)
            assertTrue(
                "the ids must be the pointer ids, not the indices",
                captured.pointers.map { it.pointerId }.toSet() == setOf(42, 43),
            )
        },

        Check("capture.pointer-down-and-pointer-up-are-handled") {
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 0, 0, 1000L))
            session.onObservation(pointerDownEvent(1, 100, 100, 1100L))
            assertTrue("a second finger must be seen", session.sawMultiplePointers)
            assertEquals("the primary pointer is the earliest one", 0, session.primaryPointerId)
            session.onObservation(pointerUpEvent(1, 100, 100, 1200L))
            assertFalse("the gesture must still be running", session.isFinished)
            session.onObservation(upEvent(0, 0, 0, 1300L))
            assertTrue("the gesture must be finished", session.isFinished)
        },

        Check("capture.samples-share-one-clock") {
            // 两根手指错开 50ms 按下 → 采样点的时间必须落在同一条轴上。
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 0, 0, 1000L))
            session.onObservation(pointerDownEvent(1, 100, 100, 1050L))
            session.onObservation(moveEvent(1060L, mapOf(0 to (5 to 0), 1 to (105 to 100))))
            session.onObservation(upEvent(0, 5, 0, 1200L))
            val captured = session.build()
            val first = assertNotNull("primary", captured.primaryPointer())
            val second = assertNotNull("secondary", captured.pointers.firstOrNull { it.pointerId == 1 })
            assertEquals("the first finger's down time", 0L, first.downTime)
            assertEquals("the second finger's down time", 50L, second.downTime)
            assertTrue(
                "the second finger's samples must be on the shared axis",
                second.samples.all { it.t >= 50L },
            )
        },

        Check("capture.cancel-stops-the-gesture") {
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 0, 0, 1000L))
            session.onObservation(cancelEvent())
            assertTrue("the gesture must be finished", session.isFinished)
        },

        Check("capture.events-after-finish-are-ignored") {
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 0, 0, 1000L))
            session.onObservation(upEvent(0, 0, 0, 1100L))
            val before = session.buildRaw().pointers.sumOf { it.samples.size }
            session.onObservation(moveEvent(1200L, mapOf(0 to (50 to 50))))
            val after = session.buildRaw().pointers.sumOf { it.samples.size }
            assertEquals("no sample may be added after the gesture ended", before, after)
        },

        // ---------------- simplify：出栈 RDP ----------------

        Check("simplify.under-budget-keeps-every-point") {
            val pointer = capturedPointer(0, straightPoints(50).map { Triple(it.x, it.y, it.t) })
            val gesture = CapturedGesture(listOf(pointer))
            val plan = GestureSimplifier.plan(gesture.pointers, MAX_TOTAL_POINTS)
            assertEquals("the raw total", 50, plan.rawTotal)
            assertEquals("the kept total", 50, plan.keptTotal)
            assertEquals("epsilon must stay 0 under budget", 0.0, plan.epsilon)
        },

        Check("simplify.over-budget-is-reduced-to-the-budget") {
            val pointer = capturedPointer(0, straightPoints(900).map { Triple(it.x, it.y, it.t) })
            val gesture = CapturedGesture(listOf(pointer))
            val plan = GestureSimplifier.plan(gesture.pointers, MAX_TOTAL_POINTS)
            assertTrue("the raw total must exceed the budget", plan.rawTotal > MAX_TOTAL_POINTS)
            assertTrue(
                "the kept total must fit into the budget (was ${plan.keptTotal})",
                plan.keptTotal <= MAX_TOTAL_POINTS,
            )
            assertTrue("epsilon must be positive", plan.epsilon > 0.0)
        },

        Check("simplify.output-is-a-subsequence-of-the-input") {
            val pointer = capturedPointer(0, straightPoints(900).map { Triple(it.x, it.y, it.t) })
            val gesture = CapturedGesture(listOf(pointer))
            val simplified = GestureSimplifier.simplify(gesture, MAX_TOTAL_POINTS)
            val before = pointer.samples
            val after = simplified.pointers.first().samples
            var cursor = 0
            for (sample in after) {
                while (cursor < before.size && before[cursor] != sample) cursor++
                assertTrue(
                    "every kept sample must come from the original list",
                    cursor < before.size,
                )
                cursor++
            }
        },

        Check("simplify.l-shape-deviation-stays-tiny") {
            // DESIGN §C.4.0 的 L 形：旧版偏差 71.6px，新方案必须 < 3px。
            val raw = lShapePoints(800)
            val pointer = capturedPointer(0, raw)
            val simplified = GestureSimplifier.simplify(CapturedGesture(listOf(pointer)), MAX_TOTAL_POINTS)
            val deviation = GestureSimplifier.maxDeviation(
                pointer.samples,
                BooleanArray(pointer.samples.size) { index ->
                    simplified.pointers.first().samples.contains(pointer.samples[index])
                },
            )
            assertTrue(
                "the L shape deviation must stay below 3px (was $deviation)",
                deviation < 3.0,
            )
        },

        Check("simplify.circle-deviation-stays-tiny") {
            // DESIGN §C.4.0 的整圈：旧版偏差 508.0px，新方案必须 < 3px。
            val raw = circlePoints(800)
            val pointer = capturedPointer(0, raw)
            val simplified = GestureSimplifier.simplify(CapturedGesture(listOf(pointer)), MAX_TOTAL_POINTS)
            val deviation = GestureSimplifier.maxDeviation(
                pointer.samples,
                BooleanArray(pointer.samples.size) { index ->
                    simplified.pointers.first().samples.contains(pointer.samples[index])
                },
            )
            assertTrue(
                "the circle deviation must stay below 3px (was $deviation)",
                deviation < 3.0,
            )
        },

        Check("simplify.pause-points-are-protected") {
            val samples = ArrayList<CapturedSample>()
            samples.add(CapturedSample(0, 0, 0L, isPause = false))
            for (i in 1..400) {
                samples.add(CapturedSample(i * 10, 0, i * 10L, isPause = false))
            }
            // 一个停顿点：坐标与前一点相同
            samples.add(CapturedSample(4000, 0, 4010L, isPause = true))
            for (i in 401..800) {
                samples.add(CapturedSample(i * 10, 0, i * 10L, isPause = false))
            }
            val pointer = CapturedPointer(0, 0L, null, samples)
            val simplified = GestureSimplifier.simplify(CapturedGesture(listOf(pointer)), 512)
            val kept = simplified.pointers.first().samples
            assertTrue(
                "the pause point must survive the simplification",
                kept.any { it.isPause },
            )
            assertEquals(
                "the pause point keeps its coordinate",
                4000,
                kept.first { it.isPause }.x,
            )
        },

        Check("simplify.single-pointer-under-budget-is-untouched") {
            val events = singlePointerScript(straightPoints(30))
            val session = GestureCaptureSession()
            for (event in events) {
                session.onObservation(TouchEventTranslator.translate(event)!!)
            }
            val raw = session.buildRaw()
            val simplified = GestureSimplifier.simplify(raw, MAX_TOTAL_POINTS)
            assertEquals(
                "the sample list must be unchanged under the budget",
                raw.pointers.first().samples,
                simplified.pointers.first().samples,
            )
            assertEquals(
                "the serial must be unchanged under the budget",
                CapturedGestureCodec.encodeLegacy(raw),
                CapturedGestureCodec.encodeLegacy(simplified),
            )
        },

        Check("simplify.fairness-fallback-is-recorded-not-silent") {
            // 一根直线 + 一根圆弧，总量超预算：直线在任何 epsilon 下都只剩 2 点。
            val straight = capturedPointer(0, straightPoints(300).map { Triple(it.x, it.y, it.t) })
            val circle = capturedPointer(1, circlePoints(300))
            val plan = GestureSimplifier.plan(listOf(straight, circle), MAX_TOTAL_POINTS)
            assertTrue(
                "the starved pointer must be reported, not silently dropped",
                plan.starvedPointers.isNotEmpty() || plan.fairnessFallback,
            )
            assertTrue(
                "the kept total must never exceed the budget on the non fallback path",
                plan.keptTotal <= MAX_TOTAL_POINTS || plan.fairnessFallback,
            )
        },

        Check("simplify.every-pointer-keeps-its-first-and-last-sample") {
            // 两条相距 10px 的**平行直线**，各 300 点（总量 600 > 预算 512）。
            //
            // 按指分组 RDP：每根各自塌缩成「自己的首尾两点」—— 首点（DOWN 点）
            // 与末点都是**语义**（轨迹的起点与终点），任何情况下都不能丢。
            //
            // 若改成「全局 RDP」（把两条轨迹首尾接成一条再简化），这条链子会被
            // 近似成「第一根的首点 → 第二根的末点」一条直线，于是**第一根的末点**
            // 与**第二根的首点**被丢掉 —— 两条轨迹的端点都没了。
            val first = capturedPointer(0, straightPoints(300).map { Triple(it.x, it.y, it.t) })
            val second = capturedPointer(
                1,
                straightPoints(300).map { Triple(it.x, it.y + 10, it.t) },
            )
            val simplified = GestureSimplifier.simplify(
                CapturedGesture(listOf(first, second)),
                MAX_TOTAL_POINTS,
            )
            assertEquals("both pointers must survive", 2, simplified.pointers.size)
            val originals = listOf(first, second)
            for (index in simplified.pointers.indices) {
                val original = originals[index]
                val kept = simplified.pointers[index].samples
                assertTrue("a pointer must keep at least one sample", kept.isNotEmpty())
                assertEquals(
                    "the DOWN point of pointer $index must be kept",
                    original.samples.first(),
                    kept.first(),
                )
                assertEquals(
                    "the last point of pointer $index must be kept",
                    original.samples.last(),
                    kept.last(),
                )
            }
        },

        Check("simplify.min-points-per-pointer-constant-is-used") {
            assertEquals(
                "the fairness threshold must be the shared constant",
                8,
                MIN_POINTS_PER_POINTER,
            )
        },

        // ---------------- legacy-codec：旧格式位序 ----------------

        Check("legacy-codec.encode-puts-x-in-the-high-16-bits") {
            // x=10, y=20, duration=0 → 0x000A0014
            assertEquals(
                "the legacy layout is x shl 16 or y or (duration shl 32)",
                "a0014",
                GestureCodec.packLegacy(10, 20, 0L),
            )
        },

        Check("legacy-codec.new-format-puts-x-in-the-low-16-bits") {
            // x=10, y=20, t=0 → 0x0014_000A
            assertEquals(
                "the new layout is x or (y shl 16) or (t shl 32)",
                "14000a",
                GestureCodec.packSample(10, 20, 0L),
            )
        },

        Check("legacy-codec.encode-appends-a-separator-after-every-item") {
            val pointer = capturedPointer(
                0,
                listOf(
                    Triple(10, 20, 0L),
                    Triple(30, 40, 16L),
                ),
            )
            val serial = CapturedGestureCodec.encodeLegacy(pointer)
            assertTrue("the serial must end with ';'", serial.endsWith(";"))
            assertEquals(
                "the serial must have the DOWN item plus one move item",
                2,
                serial.split(';').count { it.isNotEmpty() },
            )
        },

        Check("legacy-codec.decode-round-trips") {
            val pointer = capturedPointer(
                0,
                listOf(
                    Triple(10, 20, 0L),
                    Triple(30, 40, 16L),
                    Triple(50, 60, 32L),
                ),
            )
            val serial = CapturedGestureCodec.encodeLegacy(pointer)
            val decoded = CapturedGestureCodec.decodeLegacy(serial)
            val track = assertNotNull("a pointer", decoded.primaryPointer())
            assertEquals("the sample count", 3, track.samples.size)
            assertEquals("x of the first sample", 10, track.samples[0].x)
            assertEquals("y of the first sample", 20, track.samples[0].y)
            assertEquals("t of the second sample", 16L, track.samples[1].t)
            assertEquals("x of the third sample", 50, track.samples[2].x)
            assertEquals("y of the third sample", 60, track.samples[2].y)
        },

        Check("legacy-codec.decode-marks-repeated-coordinates-as-pauses") {
            val pointer = capturedPointer(
                0,
                listOf(
                    Triple(10, 20, 0L),
                    Triple(10, 20, 50L),
                    Triple(30, 40, 80L),
                ),
            )
            val decoded = CapturedGestureCodec.decodeLegacy(CapturedGestureCodec.encodeLegacy(pointer))
            val track = assertNotNull("a pointer", decoded.primaryPointer())
            assertFalse("the first sample is not a pause", track.samples[0].isPause)
            assertTrue("a repeated coordinate is a pause", track.samples[1].isPause)
            assertFalse("a moved sample is not a pause", track.samples[2].isPause)
        },

        Check("legacy-codec.decode-uses-the-first-item-as-the-down-point") {
            val decoded = CapturedGestureCodec.decodeLegacy("a0014;")
            val track = assertNotNull("a pointer", decoded.primaryPointer())
            assertEquals("the down time of a migrated gesture is 0", 0L, track.downTime)
            assertEquals("x of the down point", 10, track.samples[0].x)
            assertEquals("y of the down point", 20, track.samples[0].y)
        },

        Check("legacy-codec.new-format-is-recognized") {
            assertTrue(
                "the new format must be recognisable by its prefix",
                GestureCodec.isMultiFormat("m1:0,0:0"),
            )
            assertFalse(
                "the legacy format must not look like the new one",
                GestureCodec.isMultiFormat("a0014;"),
            )
        },

        // ---------------- translation：事件翻译 ----------------

        Check("translation.down-produces-one-point-at-the-action-index") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.DOWN,
                    actionIndex = 0,
                    pointerOrder = listOf(3),
                    frames = listOf(SyntheticFrame(1000L, mapOf(3 to (50 to 60)))),
                )
            )
            val obs = assertNotNull("an observation", observation)
            assertEquals("the action", TouchAction.DOWN, obs.action)
            assertEquals("one batch", 1, obs.batches.size)
            assertEquals("one point", 1, obs.batches[0].points.size)
            assertEquals("the pointer id", 3, obs.batches[0].points[0].pointerId)
            assertEquals("x", 50, obs.batches[0].points[0].x)
            assertEquals("y", 60, obs.batches[0].points[0].y)
        },

        Check("translation.pointer-down-uses-the-action-index") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.POINTER_DOWN,
                    actionIndex = 1,
                    pointerOrder = listOf(3, 4),
                    frames = listOf(
                        SyntheticFrame(1000L, mapOf(3 to (50 to 60), 4 to (70 to 80)))
                    ),
                )
            )
            val obs = assertNotNull("an observation", observation)
            assertEquals("the action", TouchAction.POINTER_DOWN, obs.action)
            assertEquals("the point must be the action index one", 4, obs.batches[0].points[0].pointerId)
        },

        Check("translation.move-produces-history-plus-current") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.MOVE,
                    actionIndex = 0,
                    pointerOrder = listOf(0, 1),
                    frames = listOf(
                        SyntheticFrame(1000L, mapOf(0 to (1 to 2), 1 to (3 to 4))),
                        SyntheticFrame(1016L, mapOf(0 to (5 to 6), 1 to (7 to 8))),
                        SyntheticFrame(1032L, mapOf(0 to (9 to 10), 1 to (11 to 12))),
                    ),
                )
            )
            val obs = assertNotNull("an observation", observation)
            assertEquals("history (2) plus current (1)", 3, obs.batches.size)
            assertEquals("the time of the first batch", 1000L, obs.batches[0].t)
            assertEquals("the time of the last batch", 1032L, obs.batches[2].t)
            assertEquals("every batch holds every pointer", 2, obs.batches[0].points.size)
        },

        Check("translation.move-uses-the-raw-coordinates-for-pointer-zero") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.MOVE,
                    actionIndex = 0,
                    pointerOrder = listOf(0, 1),
                    frames = listOf(
                        SyntheticFrame(1000L, mapOf(0 to (110 to 120), 1 to (210 to 220))),
                    ),
                    viewOffsetX = 37,
                    viewOffsetY = 91,
                )
            )
            val obs = assertNotNull("an observation", observation)
            val current = obs.batches.last()
            assertEquals("pointer 0 uses the raw coordinates", 110, current.points[0].x)
            assertEquals("pointer 0 uses the raw coordinates", 120, current.points[0].y)
            assertEquals("pointer 1 uses the view coordinates plus the offset", 210, current.points[1].x)
            assertEquals("pointer 1 uses the view coordinates plus the offset", 220, current.points[1].y)
        },

        Check("translation.historical-coordinates-add-the-view-offset") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.MOVE,
                    actionIndex = 0,
                    pointerOrder = listOf(0),
                    frames = listOf(
                        SyntheticFrame(1000L, mapOf(0 to (110 to 120))),
                        SyntheticFrame(1016L, mapOf(0 to (130 to 140))),
                    ),
                    viewOffsetX = 37,
                    viewOffsetY = 91,
                )
            )
            val obs = assertNotNull("an observation", observation)
            assertEquals("the historical x", 110, obs.batches[0].points[0].x)
            assertEquals("the historical y", 120, obs.batches[0].points[0].y)
        },

        Check("translation.cancel-produces-no-batches") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = TouchActions.CANCEL,
                    actionIndex = 0,
                    pointerOrder = listOf(0),
                    frames = listOf(SyntheticFrame(1000L, mapOf(0 to (1 to 2)))),
                )
            )
            val obs = assertNotNull("an observation", observation)
            assertEquals("the action", TouchAction.CANCEL, obs.action)
            assertEquals("no batch", 0, obs.batches.size)
        },

        Check("translation.unknown-action-is-ignored") {
            val observation = TouchEventTranslator.translate(
                SyntheticTouchEvent(
                    actionMasked = 99,
                    actionIndex = 0,
                    pointerOrder = listOf(0),
                    frames = listOf(SyntheticFrame(1000L, mapOf(0 to (1 to 2)))),
                )
            )
            assertNull("an unknown action must produce no observation", observation)
        },

        // ---------------- fault：非法输入与边界 ----------------

        Check("fault.legacy-decode-of-an-empty-string-is-safe") {
            val decoded = CapturedGestureCodec.decodeLegacy("")
            assertEquals("no pointer", 0, decoded.pointers.size)
        },

        Check("fault.legacy-decode-of-garbage-is-safe") {
            val decoded = CapturedGestureCodec.decodeLegacy("zzz;nothex;;")
            // 宽容解码：坏 token 被跳过
            assertTrue("the result must not throw", decoded.pointers.size <= 1)
        },

        Check("fault.simplify-of-an-empty-gesture-is-safe") {
            val simplified = GestureSimplifier.simplify(CapturedGesture(emptyList()), 512)
            assertEquals("no pointer", 0, simplified.pointers.size)
        },

        Check("fault.encode-of-a-pointer-without-samples-throws") {
            val pointer = CapturedPointer(0, 0L, null, emptyList())
            var threw = false
            try {
                CapturedGestureCodec.encodeLegacy(pointer)
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue("encoding an empty pointer must throw", threw)
        },

        Check("fault.capture-session-tolerates-an-empty-observation") {
            val session = GestureCaptureSession()
            session.onObservation(TouchObservation(TouchAction.CANCEL, emptyList()))
            assertTrue("the gesture must be finished", session.isFinished)
            assertEquals("no pointer", 0, session.buildRaw().pointers.size)
        },

        Check("fault.multi-touch-model-accepts-the-captured-gesture") {
            val session = GestureCaptureSession()
            session.onObservation(downEvent(0, 0, 0, 1000L))
            session.onObservation(pointerDownEvent(1, 100, 100, 1050L))
            session.onObservation(upEvent(0, 0, 0, 1100L))
            session.onObservation(pointerUpEvent(1, 100, 100, 1200L))
            val captured = session.build()
            val model: MultiTouchGesture = captured.toMultiTouchGesture()
            assertEquals("the model must carry both pointers", 2, model.pointers.size)
        },
    )

    // ------------------------------------------------------------------ 工具

    /**
     * 跑所有断言，返回**失败描述**列表（空列表 = 全过）。
     *
     * @param filter 只跑名字满足该前缀的用例（null = 全部）
     */
    fun failures(filter: String? = null): List<String> {
        val failed = ArrayList<String>()
        for (check in all) {
            if (filter != null && !check.name.startsWith(filter)) continue
            try {
                check.body()
            } catch (e: AssertionError) {
                failed.add("${check.name} :: ${e.message}")
            } catch (e: Throwable) {
                failed.add("${check.name} :: unexpected ${e::class.simpleName}: ${e.message}")
            }
        }
        return failed
    }

    /** 用例名列表（供 JUnit 分组用）。 */
    fun names(filter: String? = null): List<String> =
        all.map { it.name }.filter { filter == null || it.startsWith(filter) }

    /**
     * 跨实现对照用的 serial 样本（供 `verify_fix.py` 的 L2 层用）。
     *
     * 每个条目 = 一个固定的单指脚本 → **新实现**产出的旧格式 serial。
     * `golden_recorder.py` 用**完全独立的 Python 实现**重算 1.6.9.24 的采样规则，
     * 两边必须逐字节相同 —— 两个互不相见的实现算出同一个串，才说明新实现真的
     * 复刻了旧版，而不是「自己和自己比」。
     */
    fun serialFixtures(): Map<String, String> {
        val fixtures = LinkedHashMap<String, List<Pt>>()
        fixtures["straight30"] = straightPoints(30)
        fixtures["straight40"] = straightPoints(40)
        fixtures["jittery40"] = jitteryPoints(40)
        val still = ArrayList<Pt>()
        still.addAll(straightPoints(10))
        still.addAll(straightPoints(10, t0 = 1000L + 9 * 16L + 200L))
        fixtures["still200"] = still
        val clamped = listOf(
            Pt(100, 200, 1000L),
            Pt(150, 200, 3000L),
            Pt(200, 200, 3200L),
        )
        fixtures["clamped-step"] = clamped
        // 每个脚本带的 MOVE 历史片数量。必须与 golden_recorder.py 的 fixtures()
        // 完全一致 —— 那是「独立实现交叉验证」的前提。
        val historyPerMove = mapOf(
            "straight30" to 2,
            "straight40" to 2,
            "jittery40" to 2,
            "still200" to 2,
            "clamped-step" to 2,
        )
        val out = LinkedHashMap<String, String>()
        for ((name, points) in fixtures) {
            val events = singlePointerScript(points, historyPerMove.getValue(name))
            val session = GestureCaptureSession()
            for (event in events) {
                session.onObservation(TouchEventTranslator.translate(event)!!)
            }
            val primary = session.buildRaw().primaryPointer()
            out[name] = CapturedGestureCodec.encodeLegacy(primary!!)
        }
        return out
    }

    // ------------------------------------------------------------------ 小工具

    /**
     * 构造一个「接力」手势：两段生命周期**首尾相接、不重叠**。
     *
     * ## 为什么必须在模型层构造
     *
     * Android 的事件流里**不存在**接力：一根手指 `ACTION_UP` 意味着**最后
     * 一根**手指抬起，整个手势就此结束；之后再来的 `ACTION_DOWN` 是**另一次**
     * 独立的录制会话。所以采集器（[GestureCaptureSession]）**根本采不到**
     * 接力 —— §L4 的接力语义是给**导入 / 编辑**已有轨迹用的。
     *
     * @param touching `true` = 后一根手指与前一根**同一毫秒**抬手/按下；
     *                 `false` = 留 20ms 间隙。
     */
    private fun relayGesture(touching: Boolean = false): CapturedGesture {
        val first = capturedPointer(0, straightPoints(4).map { Triple(it.x, it.y, it.t) })
        val gap = if (touching) 0L else 20L
        val secondDown = first.upTime!! + gap
        val second = CapturedPointer(
            pointerId = 1,
            downTime = secondDown,
            upTime = secondDown + 100L,
            samples = straightPoints(4).mapIndexed { index, point ->
                CapturedSample(
                    point.x + 200,
                    point.y,
                    secondDown + index * 16L,
                    isPause = false,
                )
            },
        )
        return CapturedGesture(listOf(first, second))
    }

    private fun capturedPointer(
        pointerId: Int,
        points: List<Triple<Int, Int, Long>>,
    ): CapturedPointer {
        return CapturedPointer(
            pointerId = pointerId,
            downTime = points.first().third,
            upTime = points.last().third,
            samples = points.map { CapturedSample(it.first, it.second, it.third, isPause = false) },
        )
    }

    /** L 形轨迹（DESIGN §C.4.0 的对照形态）。 */
    private fun lShapePoints(n: Int): List<Triple<Int, Int, Long>> {
        val half = n / 2
        val out = ArrayList<Triple<Int, Int, Long>>()
        for (i in 0 until half) {
            out.add(Triple(500, 500 + 500 * i / (half - 1), i * 5L))
        }
        for (i in 0 until half) {
            out.add(Triple(500 + 500 * i / (half - 1), 1000, (half + i) * 5L))
        }
        return out
    }

    /** 整圈轨迹（DESIGN §C.4.0 的对照形态）。 */
    private fun circlePoints(n: Int): List<Triple<Int, Int, Long>> {
        return (0 until n).map { i ->
            val angle = 2.0 * Math.PI * i / (n - 1)
            Triple(
                (800 + 400 * kotlin.math.cos(angle)).toInt(),
                (800 + 400 * kotlin.math.sin(angle)).toInt(),
                i * 5L,
            )
        }
    }

    private fun downEvent(pointerId: Int, x: Int, y: Int, t: Long): TouchObservation =
        TouchObservation(
            TouchAction.DOWN,
            listOf(TouchBatch(t, listOf(TouchPoint(pointerId, 0, x, y)))),
        )

    private fun pointerDownEvent(pointerId: Int, x: Int, y: Int, t: Long): TouchObservation =
        TouchObservation(
            TouchAction.POINTER_DOWN,
            listOf(TouchBatch(t, listOf(TouchPoint(pointerId, 1, x, y)))),
        )

    private fun pointerUpEvent(pointerId: Int, x: Int, y: Int, t: Long): TouchObservation =
        TouchObservation(
            TouchAction.POINTER_UP,
            listOf(TouchBatch(t, listOf(TouchPoint(pointerId, 0, x, y)))),
        )

    private fun upEvent(pointerId: Int, x: Int, y: Int, t: Long): TouchObservation =
        TouchObservation(
            TouchAction.UP,
            listOf(TouchBatch(t, listOf(TouchPoint(pointerId, 0, x, y)))),
        )

    private fun moveEvent(t: Long, positions: Map<Int, Pair<Int, Int>>): TouchObservation =
        TouchObservation(
            TouchAction.MOVE,
            listOf(
                TouchBatch(
                    t,
                    positions.entries.mapIndexed { index, entry ->
                        TouchPoint(entry.key, index, entry.value.first, entry.value.second)
                    },
                )
            ),
        )

    private fun cancelEvent(): TouchObservation =
        TouchObservation(TouchAction.CANCEL, emptyList())
}
