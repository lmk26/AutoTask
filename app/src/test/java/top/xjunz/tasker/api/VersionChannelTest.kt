/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the beta/stable split that the update prompt depends on.
 *
 * The single most important case is
 * [stableReleaseStillPromptedWhenBetaSuppressed]: 「不再提醒」 mutes betas only,
 * so a later stable release must still raise the normal prompt.
 */
class VersionChannelTest {

    // ---------------------------------------------------------------- beta 判定

    @Test
    fun betaSuffixIsBeta() {
        assertTrue("1.6.9.27-beta".isBetaVersion())
    }

    @Test
    fun plainVersionIsNotBeta() {
        assertFalse("1.6.9.27".isBetaVersion())
    }

    @Test
    fun githubTagWithLeadingVIsBeta() {
        // GitHub tags carry a `v` prefix; Gitee tags usually do not.
        assertTrue("v1.6.9.27-beta".isBetaVersion())
        assertTrue("V1.6.9.27-beta".isBetaVersion())
    }

    @Test
    fun numberedBetaSuffixIsBeta() {
        assertTrue("1.6.9.27-beta.1".isBetaVersion())
        assertTrue("1.6.9.27-beta.2".isBetaVersion())
        assertTrue("v1.6.9.27-Beta.3".isBetaVersion())
    }

    @Test
    fun caseInsensitiveSuffixIsBeta() {
        assertTrue("1.6.9.27-BETA".isBetaVersion())
        assertTrue("1.6.9.27-Beta".isBetaVersion())
    }

    @Test
    fun betaInCorePositionIsNotBeta() {
        // The marker must live in the pre-release section, not the core.
        assertFalse("1.6.9.beta-hotfix".isBetaVersion())
        assertFalse("1.6.9.beta".isBetaVersion())
    }

    @Test
    fun nonBetaPreReleaseIsNotBeta() {
        assertFalse("1.6.9.27-rc1".isBetaVersion())
        assertFalse("1.6.9.27-alpha".isBetaVersion())
        assertFalse("1.6.9.27-debug".isBetaVersion())
        assertFalse("1.5.1-debug".isBetaVersion())
        assertFalse("v1.4.7r56".isBetaVersion())
    }

    @Test
    fun betaAsWordPrefixIsNotBeta() {
        // `betamax` merely starts with "beta"; a bare contains() would fail here.
        assertFalse("1.6.9.27-betamax".isBetaVersion())
        assertFalse("1.6.9.27-betaX".isBetaVersion())
    }

    @Test
    fun bareBetaDotIsNotBeta() {
        // A trailing `beta.` has no identifier after the dot, so it names nothing.
        assertFalse("1.6.9.27-beta.".isBetaVersion())
    }

    @Test
    fun blankVersionIsNotBeta() {
        assertFalse("".isBetaVersion())
        assertFalse("   ".isBetaVersion())
        assertFalse("-beta".isBetaVersion())
    }

    @Test
    fun surroundingWhitespaceIsIgnored() {
        assertTrue("  1.6.9.27-beta  ".isBetaVersion())
    }

    // -------------------------------------------------------------- 弹窗分流

    @Test
    fun betaAndNotSuppressedShowsBetaPrompt() {
        assertEquals(
            UpdatePromptKind.BETA,
            decideUpdatePrompt(hasUpdate = true, isBeta = true, suppressBeta = false)
        )
    }

    @Test
    fun betaAndSuppressedIsSilent() {
        assertEquals(
            UpdatePromptKind.NONE,
            decideUpdatePrompt(hasUpdate = true, isBeta = true, suppressBeta = true)
        )
    }

    @Test
    fun stableReleaseStillPromptedWhenBetaSuppressed() {
        // The user's key requirement: muting betas must never mute stable.
        assertEquals(
            UpdatePromptKind.NORMAL,
            decideUpdatePrompt(hasUpdate = true, isBeta = false, suppressBeta = true)
        )
    }

    @Test
    fun stableReleasePromptedWhenBetaNotSuppressed() {
        assertEquals(
            UpdatePromptKind.NORMAL,
            decideUpdatePrompt(hasUpdate = true, isBeta = false, suppressBeta = false)
        )
    }

    @Test
    fun noUpdateNeverPrompts() {
        for (isBeta in listOf(true, false)) {
            for (suppress in listOf(true, false)) {
                assertEquals(
                    UpdatePromptKind.NONE,
                    decideUpdatePrompt(hasUpdate = false, isBeta = isBeta, suppressBeta = suppress)
                )
            }
        }
    }
}
