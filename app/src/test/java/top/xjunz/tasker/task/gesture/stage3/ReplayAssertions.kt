/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.stage3

import top.xjunz.tasker.task.gesture.multitouch.GestureCodec
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchGesture
import top.xjunz.tasker.task.gesture.multitouch.MultiTouchReplayPlanner
import top.xjunz.tasker.task.gesture.multitouch.PointerTrack
import top.xjunz.tasker.task.gesture.multitouch.ReplayCapability
import top.xjunz.tasker.task.gesture.multitouch.ReplayPath
import top.xjunz.tasker.task.gesture.multitouch.ReplaySupport
import top.xjunz.tasker.task.gesture.multitouch.Sample

/**
 * 阶段 3（多指手势接进 `m1:` 编码与回放）的**唯一断言源**。
 *
 * ## 为什么不写在 JUnit 里
 *
 * 本工程的 kapt 在 UnitTest 变体上是坏的（`friendPathsSet` 求值失败），
 * `gradlew :app:testReleaseUnitTest` 跑不起来。所以断言必须能**独立编译、独立运行**：
 *
 * - 本文件 = 断言逻辑（纯 Kotlin，无 JUnit、无 `android.*`）
 * - `analysis-20261213-gesture-stage3/harness/ReplaySelfCheck.kt` = 独立 main() 驱动
 *
 * 两者共用同一份断言 → 不会出现「单测过了但独立 harness 挂了」的双轨漂移。
 *
 * ## 断言分组
 *
 * | 前缀 | 覆盖的东西 |
 * |---|---|
 * | `capability.` | 能力分级：谁 Full、谁 Degraded、谁 Unsupported（§D.5） |
 * | `plan.` | 回放计划：错开按下可一次派发、错开抬起走链式、零长路径补 1px、时间轴不偏 |
 * | `privileged.` | Shizuku 通道的动作序列（无损，不补齐） |
 * | `codec.` | `m1:` 往返（阶段 1 定稿的编解码，阶段 3 只做接线，不改语义） |
 * | `legacy.` | 单指零回归：旧格式仍逐字节成立 |
 * | `fault.` | 坏数据不崩 |
 */
object ReplayChecks {

    /** 一个断言用例。[body] 失败时抛 [AssertionError]。 */
    class Check(val name: String, val body: () -> Unit)

    // ------------------------------------------------------------------ 断言小工具

    private fun assertTrue(message: String, condition: Boolean) {
        if (!condition) throw AssertionError(message)
    }

    private fun <T> assertEquals(message: String, expected: T, actual: T) {
        if (expected != actual) {
            throw AssertionError("$message: expected <$expected> but was <$actual>")
        }
    }

    private fun assertNotEquals(message: String, unexpected: Any?, actual: Any?) {
        if (unexpected == actual) {
            throw AssertionError("$message: expected anything but <$unexpected>")
        }
    }

    // ------------------------------------------------------------------ 夹具

    /**
     * 两指**同时抬起**、**错开按下**（A 在 0ms 按下、B 在 50ms 按下，都在 320ms 抬起）。
     *
     * 这是「双指缩放」的典型形状：`Full`，一次派发，无任何语义损失。
     */
    fun pinchGesture(): MultiTouchGesture = MultiTouchGesture(
        listOf(
            PointerTrack(
                pointerId = 0, downTime = 0, upTime = 320,
                samples = listOf(Sample(100, 200, 0), Sample(60, 180, 160), Sample(40, 160, 320)),
            ),
            PointerTrack(
                pointerId = 1, downTime = 50, upTime = 320,
                samples = listOf(Sample(300, 200, 50), Sample(340, 180, 160), Sample(360, 160, 320)),
            ),
        )
    )

    /**
     * 两指**错开抬起**（A 在 200ms 抬起、B 到 320ms 才抬起）。
     *
     * 无障碍通道上这是 `DegradedExtendedTails`（A 被延长到 320ms），Shizuku 通道上是
     * `Full`（A 真的在 200ms 抬起）。
     */
    fun staggeredReleaseGesture(): MultiTouchGesture = MultiTouchGesture(
        listOf(
            PointerTrack(
                pointerId = 0, downTime = 0, upTime = 200,
                samples = listOf(Sample(100, 200, 0), Sample(140, 240, 200)),
            ),
            PointerTrack(
                pointerId = 1, downTime = 0, upTime = 320,
                samples = listOf(Sample(300, 200, 0), Sample(260, 240, 320)),
            ),
        )
    )

    /** 两指轻点：两根零长路径。 */
    fun twoFingerTapGesture(): MultiTouchGesture = MultiTouchGesture(
        listOf(
            PointerTrack(0, 0, 40, listOf(Sample(120, 640, 0))),
            PointerTrack(1, 0, 40, listOf(Sample(240, 640, 0))),
        )
    )

    /** 单指手势（走旧路径，不得进入多指分支）。 */
    fun singleFingerGesture(): MultiTouchGesture = MultiTouchGesture(
        listOf(
            PointerTrack(
                pointerId = 0, downTime = 0, upTime = 300,
                samples = listOf(Sample(100, 200, 0), Sample(200, 300, 300)),
            )
        )
    )

    // ------------------------------------------------------------------ 断言

    fun checks(): List<Check> = listOf(

        // ---------------------------------------------------------- capability
        Check("capability.simultaneous-release-is-full-on-a11y") {
            assertEquals(
                "双指缩放（同时抬起）在无障碍通道上必须零损失",
                ReplaySupport.Full,
                ReplayCapability.canReplay(pinchGesture(), ReplayPath.A11Y, apiLevel = 36),
            )
        },
        Check("capability.staggered-release-degrades-on-a11y-26plus") {
            assertEquals(
                "错开抬起在 API 26+ 上应降级（补齐早抬起的手指）",
                ReplaySupport.DegradedExtendedTails,
                ReplayCapability.canReplay(
                    staggeredReleaseGesture(), ReplayPath.A11Y, apiLevel = 26
                ),
            )
        },
        Check("capability.staggered-release-unsupported-on-a11y-24-25") {
            assertEquals(
                "API 24/25 没有 continueStroke，错开抬起必须 Unsupported 而不是崩",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(
                    staggeredReleaseGesture(), ReplayPath.A11Y, apiLevel = 24
                ),
            )
            assertEquals(
                "API 25 同上",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(
                    staggeredReleaseGesture(), ReplayPath.A11Y, apiLevel = 25
                ),
            )
        },
        Check("capability.simultaneous-release-is-full-even-on-api-24") {
            // 与 DESIGN.md §D.5 的刻意差异：Full 不需要 continueStroke，所以 24/25 也 Full。
            assertEquals(
                "同时抬起的多指手势在 API 24 上也是 Full（它不需要 continueStroke）",
                ReplaySupport.Full,
                ReplayCapability.canReplay(pinchGesture(), ReplayPath.A11Y, apiLevel = 24),
            )
        },
        Check("capability.staggered-press-is-full-not-degraded") {
            // ⚠️ 本断言专门钉住「判据是同时抬起，不是区间数」。
            // 错开按下会让 segments() 变成 2 段，但它完全可以如实还原。
            val gesture = pinchGesture()
            assertNotEquals(
                "夹具必须真的有两段（否则本断言没在测东西）",
                1, gesture.segments().size,
            )
            assertEquals(
                "错开按下 + 同时抬起 = Full",
                ReplaySupport.Full,
                ReplayCapability.canReplay(gesture, ReplayPath.A11Y, apiLevel = 36),
            )
        },
        Check("capability.privileged-is-always-full") {
            assertEquals(
                "Shizuku 通道上同时抬起是 Full",
                ReplaySupport.Full,
                ReplayCapability.canReplay(pinchGesture(), ReplayPath.PRIVILEGED, apiLevel = 24),
            )
            assertEquals(
                "Shizuku 通道上错开抬起也是 Full（逐帧注入，能如实表达）",
                ReplaySupport.Full,
                ReplayCapability.canReplay(
                    staggeredReleaseGesture(), ReplayPath.PRIVILEGED, apiLevel = 24
                ),
            )
        },
        Check("capability.too-many-pointers-is-unsupported") {
            val five = MultiTouchGesture(
                (0 until 5).map { index ->
                    PointerTrack(
                        index, 0, 100,
                        listOf(Sample(100 + index, 100, 0), Sample(200 + index, 200, 100)),
                    )
                }
            )
            assertEquals(
                "maxStrokes=4 时 5 指必须 Unsupported（而不是让 Builder.build() 抛）",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(five, ReplayPath.A11Y, apiLevel = 36, maxStrokes = 4),
            )
            assertEquals(
                "maxStrokes=5 时可以",
                ReplaySupport.Full,
                ReplayCapability.canReplay(five, ReplayPath.A11Y, apiLevel = 36, maxStrokes = 5),
            )
        },
        Check("capability.empty-gesture-is-unsupported") {
            assertEquals(
                "空手势必须 Unsupported（而不是抛异常）",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(
                    MultiTouchGesture(emptyList()), ReplayPath.PRIVILEGED, apiLevel = 36
                ),
            )
        },
        Check("capability.pointer-without-samples-is-unsupported") {
            val broken = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 100, emptyList()),
                    PointerTrack(1, 0, 100, listOf(Sample(10, 10, 0))),
                )
            )
            assertEquals(
                "有手指没有采样点（构造不出 Path）必须 Unsupported",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(broken, ReplayPath.A11Y, apiLevel = 36),
            )
        },

        // ---------------------------------------------------------- plan
        Check("plan.simultaneous-release-is-one-dispatch") {
            val plan = MultiTouchReplayPlanner.plan(pinchGesture())
            assertEquals("一次派发", 1, plan.dispatches.size)
            assertEquals("N 根手指 = N 条 stroke", 2, plan.dispatches[0].strokes.size)
            assertEquals(
                "第一批不是 continueStroke 出来的",
                false, plan.dispatches[0].continuesPrevious,
            )
            assertEquals(
                "模式必须是 SingleDispatch",
                "SingleDispatch", plan.mode.name,
            )
        },
        Check("plan.staggered-press-keeps-true-start-times") {
            // 错开按下：两条 stroke 的 startTime 必须等于各自录制下来的 downTime。
            val gesture = pinchGesture()
            val strokes = MultiTouchReplayPlanner.plan(gesture).dispatches.single().strokes
            val starts = strokes.map { it.startTime }.sorted()
            assertEquals("两条 stroke 的 startTime 应分别为 0 与 50", listOf(0L, 50L), starts)
            assertEquals(
                "startTime 必须取自 downTime，不能一律从 0 开始",
                gesture.pointers.map { it.downTime }.sorted(), starts,
            )
        },
        Check("plan.every-stroke-ends-at-total-duration") {
            // 一次派发里所有 stroke 必须在同一时刻结束，否则就依赖平台的补齐行为（R1）。
            val gesture = pinchGesture()
            val plan = MultiTouchReplayPlanner.plan(gesture)
            plan.dispatches.single().strokes.forEach {
                assertEquals(
                    "stroke(pointer=${it.pointerId}) 的 startTime+duration 必须等于总时长",
                    plan.totalDuration, it.startTime + it.duration,
                )
            }
        },
        Check("plan.staggered-release-chains") {
            val plan = MultiTouchReplayPlanner.plan(staggeredReleaseGesture())
            assertTrue(
                "错开抬起必须切成多批（否则早抬起的手指无从表达）",
                plan.dispatches.size >= 2,
            )
            assertEquals(
                "模式必须是 ChainedWithHolds",
                "ChainedWithHolds", plan.mode.name,
            )
        },
        Check("plan.chain-is-all-or-none") {
            // §0.1 的硬约束：每批都必须覆盖同一组手指，否则 continueStroke 非法。
            val plan = MultiTouchReplayPlanner.plan(staggeredReleaseGesture())
            val expected = plan.dispatches.first().strokes.size
            plan.dispatches.forEachIndexed { index, dispatch ->
                assertEquals(
                    "第 $index 批的 stroke 数必须与第 0 批相同（continueStroke 全有或全无）",
                    expected, dispatch.strokes.size,
                )
            }
            assertEquals(
                "第一批不是续接，之后每批都是续接",
                listOf(false, true),
                plan.dispatches.map { it.continuesPrevious },
            )
        },
        Check("plan.early-released-pointer-holds-until-end") {
            // A 在 200ms 抬起，但无障碍通道上它必须撑到 320ms → 后一批里它是 holdsOnly。
            val plan = MultiTouchReplayPlanner.plan(staggeredReleaseGesture())
            val later = plan.dispatches.drop(1).flatMap { it.strokes }.filter { it.pointerId == 0 }
            assertTrue("A 在后一批里必须仍有 stroke", later.isNotEmpty())
            assertTrue(
                "A 在后一批里必须是「原地按住」（holdsOnly）",
                later.all { it.holdsOnly },
            )
        },
        Check("plan.total-duration-is-max-end") {
            assertEquals(
                "总时长 = 最后一张手指的抬起时刻",
                320L,
                MultiTouchReplayPlanner.totalDurationOf(staggeredReleaseGesture().pointers),
            )
            assertEquals(
                "两指同时抬起时总时长也是 320",
                320L, MultiTouchReplayPlanner.plan(pinchGesture()).totalDuration,
            )
        },
        Check("plan.zero-length-path-gets-1px") {
            // StrokeDescription 不接受零长路径：双指轻点必须每根都补 1px。
            val plan = MultiTouchReplayPlanner.plan(twoFingerTapGesture())
            val strokes = plan.dispatches.single().strokes
            assertEquals("两根手指 = 两条 stroke", 2, strokes.size)
            strokes.forEach { stroke ->
                assertTrue(
                    "零长路径必须补点（pointer=${stroke.pointerId} 只给了 ${stroke.points.size} 个点）",
                    stroke.points.size >= 2,
                )
                assertNotEquals(
                    "补出来的两点不能相同（否则 Path 仍是零长）",
                    stroke.points[0], stroke.points[1],
                )
            }
        },
        Check("plan.zero-duration-gesture-still-plays") {
            // 所有手指时长都是 0：仍要产出一个可派发的计划（否则 StrokeDescription 抛）。
            val instant = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 0, listOf(Sample(10, 20, 0))),
                    PointerTrack(1, 0, 0, listOf(Sample(30, 40, 0))),
                )
            )
            val plan = MultiTouchReplayPlanner.plan(instant)
            assertTrue("必须仍有一批", plan.dispatches.isNotEmpty())
            plan.dispatches.flatMap { it.strokes }.forEach {
                assertTrue("stroke 时长必须 > 0（pointer=${it.pointerId}）", it.duration > 0)
            }
        },
        Check("plan.points-origin-preserved") {
            // 回放计划的每个 stroke 的首点必须就是录制时的起点（不能偏移）。
            val gesture = pinchGesture()
            val strokes = MultiTouchReplayPlanner.plan(gesture).dispatches.single().strokes
            gesture.pointers.forEach { track ->
                val stroke = strokes.first { it.pointerId == track.pointerId }
                assertEquals(
                    "pointer=${track.pointerId} 的首点必须是录制起点",
                    Pair(track.samples.first().x, track.samples.first().y),
                    Pair(stroke.points.first().x, stroke.points.first().y),
                )
            }
        },

        // ---------------------------------------------------------- privileged
        Check("privileged.specs-match-recorded-points") {
            val specs = MultiTouchReplayPlanner.pointerGestureSpecs(pinchGesture())
            assertEquals("两根手指", 2, specs.size)
            val first = specs.first { it.pointerId == 0 }
            assertEquals("起点 x", 100, first.startX)
            assertEquals("起点 y", 200, first.startY)
            assertEquals("downTime 必须是录制值（错开按下）", 0L, first.downTime)
            assertEquals("每个后续采样点一个动作", 2, first.actions.size)
            assertEquals(
                "动作时长必须是采样点之间的真实间隔",
                listOf(160L, 160L), first.actions.map { it.duration },
            )
            assertEquals("末点坐标", 40, first.actions.last().x)
        },
        Check("privileged.does-not-extend-early-released-pointer") {
            // ⚠️ 与 DESIGN.md §D.4 示例刻意不同：这条通道不该补 pause(tail)。
            val gesture = staggeredReleaseGesture()
            val specs = MultiTouchReplayPlanner.pointerGestureSpecs(gesture)
            val early = specs.first { it.pointerId == 0 }
            assertEquals(
                "A 的动作总时长必须就是它自己的 200ms，不能被补到 320ms",
                200L, early.totalActionDuration,
            )
            assertEquals("A 的结束时刻", 200L, early.endTime)
            val late = specs.first { it.pointerId == 1 }
            assertEquals("B 自己的时长", 320L, late.totalActionDuration)
            assertEquals("B 的结束时刻", 320L, late.endTime)
        },
        Check("privileged.staggered-press-keeps-down-times") {
            val specs = MultiTouchReplayPlanner.pointerGestureSpecs(pinchGesture())
            assertEquals(
                "错开按下必须体现在各自的 downTime（→ PointerGesture 的 delay）",
                listOf(0L, 50L), specs.map { it.downTime }.sorted(),
            )
        },
        Check("privileged.skips-pointers-without-samples") {
            val broken = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 100, emptyList()),
                    PointerTrack(1, 0, 100, listOf(Sample(10, 10, 0), Sample(20, 20, 100))),
                )
            )
            val specs = MultiTouchReplayPlanner.pointerGestureSpecs(broken)
            assertEquals("没采样点的手指被跳过，其余照常", 1, specs.size)
        },

        // ---------------------------------------------------------- codec（阶段 1 语义不变）
        Check("codec.m1-round-trip-preserves-every-sample") {
            val gesture = pinchGesture()
            val serial = GestureCodec.encode(gesture)
            assertTrue("必须带 m1: 前缀", serial.startsWith("m1:"))
            val decoded = GestureCodec.decode(serial)
            assertEquals("手指数", 2, decoded.pointers.size)
            gesture.pointers.zip(decoded.pointers).forEach { (expected, actual) ->
                assertEquals("downTime", expected.downTime, actual.downTime)
                assertEquals("upTime", expected.upTime, actual.upTime)
                assertEquals("采样点", expected.samples, actual.samples)
            }
            assertEquals("再编码必须字节一致（幂等）", serial, GestureCodec.encode(decoded))
        },
        Check("codec.m1-alphabet-is-restricted") {
            // DESIGN.md §B.2 的硬约束：serial 只含 [0-9a-fm:;,|]。
            val serial = GestureCodec.encode(pinchGesture())
            val allowed = "0123456789abcdefm:;,|"
            val illegal = serial.filter { it !in allowed }
            assertEquals("serial 里不允许出现这些字符: '$illegal'", "", illegal)
        },
        Check("codec.is-multi-pointer-requires-two-blocks") {
            assertTrue(
                "两指 serial 必须被认成多指",
                GestureCodec.isMultiPointerSerial(GestureCodec.encode(pinchGesture())),
            )
            assertTrue(
                "单指的 m1: serial 不得被认成多指",
                !GestureCodec.isMultiPointerSerial(GestureCodec.encode(singleFingerGesture())),
            )
            assertTrue(
                "旧格式 serial 不得被认成多指",
                !GestureCodec.isMultiPointerSerial("14000a;14000a0;"),
            )
        },
        Check("routing.single-m1-serial-never-takes-multi-path") {
            // ⚠️ 这是「单指零回归」最容易漏的一个口子：一条**合法的单指 `m1:`** serial
            // （`m1:` 前缀 + 只有 1 个指针块）既满足 "isMultiFormat"，也不满足
            // "isMultiPointerSerial"。若路由只看前缀，它就会掉进多指路径：
            //   - 多指计划只产生 1 条 stroke，本身能跑，所以「不崩」；
            //   - 但它会绕过 `performSinglePointerGesture`（旧路径），单指的行为就不再
            //     与 1.6.9.24 一致 —— 而这条不变量是本阶段的硬约束。
            // 本断言把「单指 m1: 必须走单指路径」钉在**判据层**，不依赖运行时探针。
            val single = singleFingerGesture()
            val serial = GestureCodec.encode(single)
            assertTrue("夹具必须真的带 m1: 前缀（got: '$serial'）", serial.startsWith("m1:"))
            assertTrue(
                "单指 m1: serial 不得被认成多指（这是路由的唯一判据）",
                !GestureCodec.isMultiPointerSerial(serial),
            )
            // 与解码结果对照：判据与「解出来几根手指」必须一致。
            assertEquals(
                "判据说不是多指，解码出来也必须只有 1 根",
                1, GestureCodec.decodeAny(serial).pointers.size,
            )
        },
        Check("routing.multi-m1-serial-has-two-blocks") {
            // 反向：真正多指的 serial 必须被判成多指，且解码出 ≥ 2 根。
            val serial = GestureCodec.encode(pinchGesture())
            assertTrue("两指 serial 必须被判成多指", GestureCodec.isMultiPointerSerial(serial))
            assertTrue("解出来必须 ≥ 2 根", GestureCodec.decodeAny(serial).pointers.size >= 2)
        },

        // ---------------------------------------------------------- legacy（单指零回归）
        Check("legacy.single-pointer-codec-matches-1624") {
            // 单指手势的旧格式编码必须仍是 1.6.9.24 的形状：以 ';' 结尾、纯十六进制、
            // 首项 duration 为 0。
            val serial = GestureCodec.encodeLegacy(singleFingerGesture())
            assertTrue("旧格式必须以 ';' 结尾（got: '${serial.takeLast(4)}'）", serial.endsWith(";"))
            assertTrue(
                "旧格式只能含 [0-9a-f;]（got: '$serial'）",
                serial.all { it in "0123456789abcdef;" },
            )
            val tokens = serial.split(';').filter { it.isNotEmpty() }
            assertEquals("两个采样点 = 两项", 2, tokens.size)
            val (x0, y0, d0) = GestureCodec.unpackLegacy(tokens[0])
            assertEquals("首项 x", 100, x0)
            assertEquals("首项 y", 200, y0)
            assertEquals("首项 duration 恒为 0", 0L, d0)
        },
        Check("legacy.decode-round-trips-to-same-samples") {
            val gesture = singleFingerGesture()
            val serial = GestureCodec.encodeLegacy(gesture)
            val decoded = GestureCodec.decodeLegacy(serial)
            assertEquals("一根手指", 1, decoded.pointers.size)
            assertEquals(
                "采样点必须无损往返",
                gesture.pointers[0].samples, decoded.pointers[0].samples,
            )
            assertEquals("upTime = 末点 t", 300L, decoded.pointers[0].upTime)
        },

        // ---------------------------------------------------------- fault
        Check("fault.empty-serial-decodes-to-empty-gesture") {
            val decoded = GestureCodec.decodeLegacy("")
            assertEquals("空 serial 不抛异常，解出空手势", 0, decoded.pointers.size)
            assertEquals(
                "空手势回放能力必须是 Unsupported",
                ReplaySupport.Unsupported,
                ReplayCapability.canReplay(decoded, ReplayPath.A11Y, apiLevel = 36),
            )
        },
        Check("fault.garbage-m1-serial-decodes-without-throwing") {
            val decoded = GestureCodec.decodeAny("m1:zzz,|:;;")
            assertEquals("坏 m1: 不抛异常", 0, decoded.pointers.size)
        },
        Check("fault.plan-of-garbage-does-not-throw") {
            val decoded = GestureCodec.decodeAny("m1:zzz,|:;;")
            val plan = MultiTouchReplayPlanner.plan(decoded)
            assertEquals("坏数据 → 空计划，不抛", 0, plan.dispatches.size)
        },
    )

    // ------------------------------------------------------------------ 驱动

    fun names(filter: String? = null): List<String> =
        checks().map { it.name }.filter { filter == null || it.startsWith(filter) }

    fun failures(filter: String? = null): List<String> {
        val result = ArrayList<String>()
        for (check in checks()) {
            if (filter != null && !check.name.startsWith(filter)) continue
            try {
                check.body()
            } catch (t: Throwable) {
                result.add("${check.name}: ${t.message}")
            }
        }
        return result
    }
}
