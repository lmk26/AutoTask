/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

/**
 * 多指手势编解码的**唯一断言源**。
 *
 * 为什么不直接把断言写在 JUnit 测试里：
 * 本工程的 kapt 在 UnitTest 变体上是坏的（`friendPathsSet` 求值失败），
 * `gradlew :shared-library:testReleaseUnitTest` 跑不起来。所以断言必须能被
 * 独立编译、独立运行（`analysis-20261205-multitouch-model/harness/` 下的
 * `GestureCodecSelfCheck.kt` 直接编译**本文件**并驱动它们）。
 *
 * 于是：
 * - 本文件 = 断言逻辑（纯 Kotlin，无 JUnit 依赖）
 * - `GestureCodecTest.kt` = JUnit 包装（按前缀分组，`@Test` 方法）
 * - `GestureCodecSelfCheck.kt` = 独立 main() 驱动（打印 PASS/FAIL 明细）
 *
 * 三者共用同一份断言 → 不会出现「单测过了但独立 harness 挂了」的双轨漂移。
 */
object GestureChecks {

    /**
     * 一个断言用例。[body] 失败时抛 [AssertionError]。
     */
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

    private fun <T> assertThrows(message: String, expected: Class<T>, body: () -> Unit) {
        try {
            body()
        } catch (e: Throwable) {
            if (expected.isInstance(e)) return
            throw AssertionError("$message: expected ${expected.simpleName} but got $e")
        }
        throw AssertionError("$message: expected ${expected.simpleName} but nothing was thrown")
    }

    // ------------------------------------------------------------------ 夹具

    private fun singlePointerGesture() = MultiTouchGesture(
        listOf(
            PointerTrack(
                pointerId = 0,
                downTime = 0,
                upTime = 300,
                samples = listOf(
                    Sample(100, 200, 0),
                    Sample(150, 250, 100),
                    Sample(200, 300, 300),
                ),
            )
        )
    )

    private fun twoPointerGesture() = MultiTouchGesture(
        listOf(
            PointerTrack(0, 0, 300, listOf(Sample(10, 20, 0), Sample(30, 40, 300))),
            PointerTrack(1, 50, 320, listOf(Sample(50, 60, 50), Sample(70, 80, 320))),
        )
    )

    // ------------------------------------------------------------------ 用例清单

    /**
     * 全部断言用例。名字前缀决定 JUnit 分组：
     * `pack.` / `legacy.` / `roundtrip.` / `fault.` / `concurrent.` / `segment.` / `degrade.`
     */
    val all: List<Check> = listOf(

        // ---------------- pack：位打包 ----------------

        Check("pack.new-layout-x-in-low-bits") {
            // x = 0x1234, y = 0x5678, t = 0x9ABC
            // => (0x1234) or (0x5678 shl 16) or (0x9ABC shl 32)
            assertEquals("packSample bit layout", "9abc56781234", GestureCodec.packSample(0x1234, 0x5678, 0x9ABC))
        },

        Check("pack.new-layout-zero") {
            assertEquals("packSample(0,0,0)", "0", GestureCodec.packSample(0, 0, 0))
        },

        Check("pack.new-layout-max") {
            assertEquals(
                "packSample(max,max,max)",
                "ffffffffffffffff",
                GestureCodec.packSample(0xFFFF, 0xFFFF, 0xFFFFFFFFL),
            )
        },

        Check("pack.new-layout-simple") {
            assertEquals("packSample(100,200,0)", "c80064", GestureCodec.packSample(100, 200, 0))
        },

        Check("pack.new-layout-t-high-bits") {
            assertEquals(
                "packSample(0xABCD,0x0FED,0x80000000)",
                "800000000fedabcd",
                GestureCodec.packSample(0xABCD, 0x0FED, 0x80000000L),
            )
        },

        Check("pack.unpack-is-inverse") {
            val token = GestureCodec.packSample(1234, 5678, 90000)
            val (x, y, t) = GestureCodec.unpackSample(token)
            assertEquals("x", 1234, x)
            assertEquals("y", 5678, y)
            assertEquals("t", 90000L, t)
        },

        Check("pack.coordinates-truncated-to-16-bits") {
            assertEquals(
                "0x10001 must truncate to 0x0001",
                GestureCodec.packSample(1, 0, 0),
                GestureCodec.packSample(0x10001, 0, 0),
            )
        },

        // ---------------- legacy：旧格式位序 ----------------

        Check("legacy.layout-x-in-high-bits") {
            // 旧格式：x shl 16 or y or (dur shl 32)
            assertEquals("packLegacy layout", "12345678", GestureCodec.packLegacy(0x1234, 0x5678, 0))
            assertEquals(
                "packLegacy with duration",
                "10006400c8",
                GestureCodec.packLegacy(100, 200, 16),
            )
        },

        Check("legacy.unpack-is-inverse") {
            val token = GestureCodec.packLegacy(100, 200, 16)
            val (x, y, duration) = GestureCodec.unpackLegacy(token)
            assertEquals("x", 100, x)
            assertEquals("y", 200, y)
            assertEquals("duration", 16L, duration)
        },

        Check("legacy.layout-is-opposite-of-new") {
            val legacy = GestureCodec.packLegacy(0x1234, 0x5678, 0)
            val modern = GestureCodec.packSample(0x1234, 0x5678, 0)
            assertFalse("legacy and new layout must not collide", legacy == modern)
            assertEquals("legacy puts x high", "12345678", legacy)
            assertEquals("new puts x low", "56781234", modern)
        },

        // ---------------- roundtrip：新格式往返 ----------------

        Check("roundtrip.single-pointer") {
            val decoded = GestureCodec.decode(GestureCodec.encode(singlePointerGesture()))
            assertEquals("pointer count", 1, decoded.pointers.size)
            val track = decoded.pointers[0]
            assertEquals("downTime", 0L, track.downTime)
            assertEquals("upTime", 300L, track.upTime)
            assertEquals("sample count", 3, track.samples.size)
            assertEquals("sample 0", Sample(100, 200, 0), track.samples[0])
            assertEquals("sample 1", Sample(150, 250, 100), track.samples[1])
            assertEquals("sample 2", Sample(200, 300, 300), track.samples[2])
        },

        Check("roundtrip.two-pointers") {
            val decoded = GestureCodec.decode(GestureCodec.encode(twoPointerGesture()))
            assertEquals("pointer count", 2, decoded.pointers.size)
            assertEquals("pointer 0 downTime", 0L, decoded.pointers[0].downTime)
            assertEquals("pointer 1 downTime", 50L, decoded.pointers[1].downTime)
            assertEquals("pointer 1 upTime", 320L, decoded.pointers[1].upTime)
            assertEquals("pointer 1 last sample", Sample(70, 80, 320), decoded.pointers[1].samples.last())
        },

        Check("roundtrip.is-idempotent") {
            val first = GestureCodec.encode(twoPointerGesture())
            val second = GestureCodec.encode(GestureCodec.decode(first))
            assertEquals("re-encode must be byte identical", first, second)
        },

        Check("roundtrip.charset-is-legal") {
            val serial = GestureCodec.encode(twoPointerGesture())
            assertTrue(
                "illegal characters in serial: $serial",
                serial.matches(Regex("[0-9a-fm:;,\\|]+")),
            )
        },

        Check("roundtrip.serial-carries-prefix") {
            assertTrue(
                "serial must carry the version prefix",
                GestureCodec.encode(singlePointerGesture()).startsWith("m1:"),
            )
        },

        Check("roundtrip.golden-vector") {
            val serial = GestureCodec.encode(twoPointerGesture())
            // Golden vector cross-checked against golden_vectors.py (independent
            // Python implementation of DESIGN.md §B.2).
            assertEquals("full golden serial", "m1:0,12c:14000a;12c0028001e|32,140:32003c0032;14000500046", serial)
        },

        Check("roundtrip.golden-vector-single-pointer") {
            val serial = GestureCodec.encode(singlePointerGesture())
            assertEquals("full golden serial", "m1:0,12c:c80064;6400fa0096;12c012c00c8", serial)
        },

        // ---------------- legacy-migration：旧格式迁移 ----------------

        Check("legacy-migration.reads-x-from-high-bits") {
            val gesture = GestureCodec.decodeLegacy("6400c8;")
            assertEquals("pointer count", 1, gesture.pointers.size)
            val sample = gesture.pointers[0].samples[0]
            assertEquals("sample count", 1, gesture.pointers[0].samples.size)
            assertEquals("x", 100, sample.x)
            assertEquals("y", 200, sample.y)
            assertEquals("t", 0L, sample.t)
        },

        Check("legacy-migration.accumulates-durations") {
            val samples = GestureCodec.decodeLegacy("6400c8;10009600fa;1000c8012c;2800c8012c;")
                .pointers[0].samples
            assertEquals("sample count", 4, samples.size)
            assertEquals("sample 0", Sample(100, 200, 0), samples[0])
            assertEquals("sample 1", Sample(150, 250, 16), samples[1])
            assertEquals("sample 2", Sample(200, 300, 32), samples[2])
            assertEquals("sample 3", Sample(200, 300, 72), samples[3])
        },

        Check("legacy-migration.zero-down-time-and-last-sample-up-time") {
            val track = GestureCodec.decodeLegacy("6400c8;10009600fa;").pointers[0]
            assertEquals("downTime must be 0", 0L, track.downTime)
            assertEquals("upTime must be the last t", 16L, track.upTime)
        },

        Check("legacy-migration.pause-is-just-a-stopped-point") {
            val samples = GestureCodec.decodeLegacy("6400c8;2800c8012c;").pointers[0].samples
            assertEquals("sample count", 2, samples.size)
            assertEquals("sample 0", Sample(100, 200, 0), samples[0])
            assertEquals("sample 1", Sample(200, 300, 40), samples[1])
        },

        Check("legacy-migration.ignores-empty-tokens") {
            val gesture = GestureCodec.decodeLegacy("6400c8;;10009600fa;;")
            assertEquals("sample count", 2, gesture.pointers[0].samples.size)
        },

        Check("legacy-migration.empty-serial-yields-no-pointers") {
            assertTrue("empty", GestureCodec.decodeLegacy("").pointers.isEmpty())
            assertTrue("only separators", GestureCodec.decodeLegacy(";;;").pointers.isEmpty())
        },

        Check("legacy-migration.skips-non-hex-tokens") {
            val gesture = GestureCodec.decodeLegacy("6400c8;zzz;10009600fa;")
            assertEquals("sample count", 2, gesture.pointers[0].samples.size)
        },

        Check("legacy-migration.round-trip-is-lossless") {
            val legacy = "6400c8;10009600fa;1000c8012c;2800c8012c;"
            val reEncoded = GestureCodec.encodeLegacy(GestureCodec.decodeLegacy(legacy))
            assertEquals("legacy -> model -> legacy must be byte identical", legacy, reEncoded)
        },

        Check("legacy-migration.decode-any-routes-by-prefix") {
            assertEquals("legacy route", 1, GestureCodec.decodeAny("6400c8;").pointers.size)
            val modern = GestureCodec.decodeAny("m1:0,12c:c80064;")
            assertEquals("modern route", 1, modern.pointers.size)
            assertEquals("modern x", 100, modern.pointers[0].samples[0].x)
        },

        // ---------------- degrade：降级编码 ----------------

        Check("degrade.single-pointer-matches-legacy-bytes") {
            val gesture = MultiTouchGesture(
                listOf(PointerTrack(0, 0, 32, listOf(Sample(100, 200, 0), Sample(200, 300, 32))))
            )
            assertEquals("legacy bytes", "6400c8;2000c8012c;", GestureCodec.encodeLegacy(gesture))
        },

        Check("degrade.picks-the-longest-lived-pointer") {
            val gesture = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 100, listOf(Sample(1, 1, 0), Sample(2, 2, 100))),
                    PointerTrack(1, 10, 500, listOf(Sample(3, 3, 10), Sample(4, 4, 500))),
                )
            )
            assertEquals("longest lived pointer wins", "30003;1ea00040004;", GestureCodec.encodeLegacy(gesture))
        },

        // ---------------- format：格式判据 ----------------

        Check("format.is-multi-format-detects-prefix") {
            assertTrue("new", GestureCodec.isMultiFormat("m1:0,12c:c80064;"))
            assertFalse("legacy", GestureCodec.isMultiFormat("6400c8;"))
            assertFalse("empty", GestureCodec.isMultiFormat(""))
        },

        Check("format.is-multi-pointer-counts-blocks") {
            assertFalse("single pointer", GestureCodec.isMultiPointerSerial("m1:0,12c:c80064;"))
            assertTrue(
                "two pointers",
                GestureCodec.isMultiPointerSerial("m1:0,12c:c80064;|32,140:3001f40190;"),
            )
            assertFalse("legacy", GestureCodec.isMultiPointerSerial("6400c8;"))
        },

        // ---------------- fault：非法输入与边界 ----------------

        Check("fault.decode-rejects-legacy-serial") {
            assertThrows(
                "decode must reject a legacy serial",
                IllegalArgumentException::class.java,
            ) { GestureCodec.decode("6400c8;") }
        },

        Check("fault.encode-rejects-empty-gesture") {
            assertThrows(
                "encode must reject an empty gesture",
                IllegalArgumentException::class.java,
            ) { GestureCodec.encode(MultiTouchGesture(emptyList())) }
        },

        Check("fault.encode-rejects-pointer-without-samples") {
            assertThrows(
                "encode must reject a pointer without samples",
                IllegalArgumentException::class.java,
            ) { GestureCodec.encode(MultiTouchGesture(listOf(PointerTrack(0, 0, 10, emptyList())))) }
        },

        Check("fault.decode-skips-pointer-with-malformed-header") {
            val decoded = GestureCodec.decode("m1:garbage|0,12c:c80064;")
            assertEquals("good block must survive", 1, decoded.pointers.size)
        },

        Check("fault.decode-skips-malformed-sample") {
            val decoded = GestureCodec.decode("m1:0,12c:c80064;zzz;6400fa0096;")
            assertEquals("pointer count", 1, decoded.pointers.size)
            assertEquals("sample count", 2, decoded.pointers[0].samples.size)
            assertEquals("sample 1", Sample(150, 250, 100), decoded.pointers[0].samples[1])
        },

        Check("fault.decode-keeps-empty-up-time-as-still-down") {
            val decoded = GestureCodec.decode("m1:0,:300020001")
            assertEquals("pointer count", 1, decoded.pointers.size)
            assertNull("upTime must be null", decoded.pointers[0].upTime)
            assertEquals("sample", Sample(1, 2, 3), decoded.pointers[0].samples[0])
        },

        Check("fault.decode-drops-pointer-without-samples") {
            val decoded = GestureCodec.decode("m1:0,12c:|32,140:3001f40190;")
            assertEquals("pointer count", 1, decoded.pointers.size)
        },

        Check("fault.negative-coordinates-truncate-to-16-bits") {
            val packed = GestureCodec.packSample(-1, -1, 0)
            assertEquals("packed", "ffffffff", packed)
            val (x, y, _) = GestureCodec.unpackSample(packed)
            assertEquals("x", 0xFFFF, x)
            assertEquals("y", 0xFFFF, y)
        },

        Check("fault.huge-timestamp-truncates-to-32-bits") {
            val packed = GestureCodec.packSample(0, 0, 0x1_0000_0000L)
            assertEquals("packed", "0", packed)
            val (_, _, t) = GestureCodec.unpackSample(packed)
            assertEquals("t", 0L, t)
        },

        Check("fault.max-timestamp-survives-round-trip") {
            val packed = GestureCodec.packSample(0, 0, 0xFFFFFFFFL)
            assertEquals("packed", "ffffffff00000000", packed)
            val (_, _, t) = GestureCodec.unpackSample(packed)
            assertEquals("t", 0xFFFFFFFFL, t)
        },

        // ---------------- concurrent：并发数 ----------------

        Check("concurrent.overlapping-intervals-count-as-two") {
            val gesture = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 300, listOf(Sample(0, 0, 0))),
                    PointerTrack(1, 50, 320, listOf(Sample(1, 1, 50))),
                )
            )
            assertEquals("max concurrent", 2, gesture.maxConcurrentPointers)
        },

        Check("concurrent.relay-touch-counts-as-one") {
            val gesture = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 200, listOf(Sample(0, 0, 0))),
                    PointerTrack(1, 200, 400, listOf(Sample(1, 1, 200))),
                )
            )
            assertEquals("max concurrent", 1, gesture.maxConcurrentPointers)
        },

        Check("concurrent.empty-gesture-is-zero") {
            assertEquals("max concurrent", 0, MultiTouchGesture(emptyList()).maxConcurrentPointers)
        },

        Check("concurrent.is-multi-pointer-counts-distinct-pointers") {
            val single = MultiTouchGesture(listOf(PointerTrack(0, 0, 10, listOf(Sample(0, 0, 0)))))
            assertFalse("single", single.isMultiPointer)
            val two = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 10, listOf(Sample(0, 0, 0))),
                    PointerTrack(1, 200, 210, listOf(Sample(1, 1, 200))),
                )
            )
            assertTrue("two", two.isMultiPointer)
        },

        // ---------------- segment：区间切分 ----------------

        Check("segment.splits-at-down-and-up") {
            val gesture = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 300, listOf(Sample(0, 0, 0))),
                    PointerTrack(1, 50, 320, listOf(Sample(1, 1, 50))),
                )
            )
            val segments = gesture.segments()
            assertEquals("segment count", 3, segments.size)
            assertEquals("start of segment 0", 0L, segments[0].startTime)
            assertEquals("end of segment 0", 50L, segments[0].endTime)
            assertEquals("active in segment 0", 1, segments[0].active.size)
            assertEquals("active in segment 1", 2, segments[1].active.size)
            assertEquals("active in segment 2", 1, segments[2].active.size)
        },

        Check("segment.are-contiguous-and-cover-the-gesture") {
            val gesture = MultiTouchGesture(
                listOf(
                    PointerTrack(0, 0, 300, listOf(Sample(0, 0, 0))),
                    PointerTrack(1, 50, 320, listOf(Sample(1, 1, 50))),
                )
            )
            val segments = gesture.segments()
            assertEquals("first start", 0L, segments.first().startTime)
            assertEquals("last end", gesture.duration, segments.last().endTime)
            for (i in 0 until segments.size - 1) {
                assertEquals("segments must touch", segments[i].endTime, segments[i + 1].startTime)
            }
        },
    )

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

    /**
     * 用例名列表（供 JUnit 分组用）。
     */
    fun names(filter: String? = null): List<String> =
        all.map { it.name }.filter { filter == null || it.startsWith(filter) }
}
