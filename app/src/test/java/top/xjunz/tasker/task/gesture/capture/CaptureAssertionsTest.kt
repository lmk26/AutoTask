/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.gesture.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 阶段 2（录制侧重写）的单元测试（JUnit 4）。
 *
 * 断言本身在 [CaptureChecks] 里 —— 它被本文件和独立自检程序
 * （`analysis-20261205-multitouch-stage2/harness/CaptureSelfCheck.kt`）**共用**，
 * 这样不会出现「单测过了但独立 harness 挂了」的双轨漂移。
 *
 * ⚠️ 本工程的 kapt 在 UnitTest 变体上是坏的（`friendPathsSet` 求值失败），
 * `gradlew :app:testReleaseUnitTest` 跑不起来。真正被 CI 跑的是
 * `analysis-20261205-multitouch-stage2/run_harness.sh`（kotlinc 独立编译 + 运行），
 * 它驱动的是**同一份** [CaptureChecks]。
 *
 * 每个 `@Test` 方法对应一个前缀分组，失败时会把该组里每条断言的失败原因都列出来。
 */
class CaptureAssertionsTest {

    @Test
    fun singlePointerIsByteIdenticalToTheLegacyRecorder() {
        assertGroup("differential.")
    }

    @Test
    fun multiPointerCaptureIsCorrect() {
        assertGroup("capture.")
    }

    @Test
    fun simplificationRespectsTheBudget() {
        assertGroup("simplify.")
    }

    @Test
    fun legacyCodecUsesTheLegacyBitLayout() {
        assertGroup("legacy-codec.")
    }

    @Test
    fun eventTranslationIsCorrect() {
        assertGroup("translation.")
    }

    @Test
    fun malformedInputIsTolerated() {
        assertGroup("fault.")
    }

    @Test
    fun everyCheckIsCoveredByAGroup() {
        // 防止以后往 CaptureChecks 里加用例却忘了加分组 —— 那会让新用例静默不跑。
        val grouped = listOf(
            "differential.", "capture.", "simplify.", "legacy-codec.", "translation.", "fault.",
        )
        val covered = grouped.flatMap { CaptureChecks.names(it) }
        assertEquals(
            "every check must belong to exactly one group",
            CaptureChecks.names().sorted(),
            covered.distinct().sorted(),
        )
    }

    private fun assertGroup(prefix: String) {
        val failures = CaptureChecks.failures(prefix)
        if (failures.isNotEmpty()) {
            throw AssertionError(
                "group '$prefix' failed (${failures.size} case(s)):\n" +
                    failures.joinToString("\n") { "  - $it" }
            )
        }
    }
}
