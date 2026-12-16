/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.multitouch

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [GestureCodec] / [MultiTouchGesture] 的单元测试（JUnit 4）。
 *
 * 断言本身在 [GestureChecks] 里 —— 它被本文件和独立自检程序
 * （`analysis-20261205-multitouch-model/harness/GestureCodecSelfCheck.kt`）**共用**，
 * 这样不会出现「单测过了但独立 harness 挂了」的双轨漂移。
 *
 * ⚠️ 本工程的 kapt 在 UnitTest 变体上是坏的（`friendPathsSet` 求值失败），
 * `gradlew :shared-library:testReleaseUnitTest` 跑不起来。真正被 CI 跑的是
 * `analysis-20261205-multitouch-model/run_harness.sh`（kotlinc 独立编译 + 运行），
 * 它驱动的是**同一份** [GestureChecks]。
 *
 * 每个 `@Test` 方法对应一个前缀分组，失败时会把该组里每条断言的失败原因都列出来。
 */
class GestureCodecTest {

    @Test
    fun packLayoutIsCorrect() {
        assertGroup("pack.")
    }

    @Test
    fun legacyLayoutIsCorrect() {
        assertGroup("legacy.")
    }

    @Test
    fun newFormatRoundTripIsLossless() {
        assertGroup("roundtrip.")
    }

    @Test
    fun legacyMigrationIsCorrect() {
        assertGroup("legacy-migration.")
    }

    @Test
    fun downgradeEncodingIsCorrect() {
        assertGroup("degrade.")
    }

    @Test
    fun formatPredicatesAreCorrect() {
        assertGroup("format.")
    }

    @Test
    fun malformedInputIsTolerated() {
        assertGroup("fault.")
    }

    @Test
    fun concurrencyIsDetectedCorrectly() {
        assertGroup("concurrent.")
    }

    @Test
    fun segmentsAreSplitCorrectly() {
        assertGroup("segment.")
    }

    @Test
    fun everyCheckIsCoveredByAGroup() {
        // 防止以后往 GestureChecks 里加用例却忘了加分组 —— 那会让新用例静默不跑。
        val grouped = listOf(
            "pack.", "legacy.", "roundtrip.", "legacy-migration.", "degrade.",
            "format.", "fault.", "concurrent.", "segment.",
        )
        val covered = grouped.flatMap { GestureChecks.names(it) }
        assertEquals(
            "every check must belong to exactly one group",
            GestureChecks.names().sorted(),
            covered.distinct().sorted(),
        )
    }

    private fun assertGroup(prefix: String) {
        val failures = GestureChecks.failures(prefix)
        if (failures.isNotEmpty()) {
            throw AssertionError(
                "group '$prefix' failed (${failures.size} case(s)):\n" +
                    failures.joinToString("\n") { "  - $it" }
            )
        }
    }
}
