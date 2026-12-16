/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.task

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The failure reason is the only thing the user (and an exported trace.log) gets to explain a
 * failed run, so its two hard properties are pinned here:
 *
 *  1. it is BOUNDED — a shell action's stderr or a stack trace can be kilobytes, and neither
 *     trace.log (4MB / 3h window) nor a two-line snapshot row can absorb that;
 *  2. it is ONE LINE — `sh`/`svc` write several stderr lines; an unflattened payload would break
 *     the one-line-per-event log format and be impossible to grep;
 *  3. it never disappears — an absent cause renders a placeholder instead of nothing, because
 *     "a red cross with no text" is the bug this whole change exists to remove.
 *
 * @author xjunz 2024/12/04
 */
class FailureReasonTest {

    @Test
    fun shortValueIsPreservedVerbatim() {
        assertEquals("svc: not found", formatFailureReason("svc: not found", null))
    }

    @Test
    fun longStderrIsTruncatedAndSaysSo() {
        val huge = "E/" + "x".repeat(5000)
        val out = formatFailureReason(huge, null)!!
        assertTrue("must not keep the whole payload", out.length < 400)
        assertTrue("must keep the head of the message", out.startsWith("E/xxx"))
        assertTrue("must announce the cut", out.contains("truncated"))
        assertTrue("must report the real length", out.contains("${huge.length} chars total"))
    }

    @Test
    fun reasonIsBoundedByMaxCharsConstant() {
        val out = formatFailureReason("y".repeat(10_000), null)!!
        // take(MAX) + "…(truncated, N chars total)" -> bounded by the cap plus a short suffix.
        assertTrue(
            "output must stay near MAX_FAILURE_REASON_CHARS, was ${out.length}",
            out.length <= MAX_FAILURE_REASON_CHARS + 60
        )
        assertTrue(MAX_FAILURE_REASON_CHARS in 100..400)
    }

    @Test
    fun multiLineStderrIsFlattenedToOneLine() {
        val stderr = "svc: Cannot find service data\nUsage: svc data enable|disable\n\nTry again"
        val out = formatFailureReason(stderr, null)!!
        assertFalse("no newlines may survive", out.contains('\n'))
        assertFalse("no CR may survive", out.contains('\r'))
        assertFalse("no double spaces (collapsed)", out.contains("  "))
        assertTrue(out.contains("svc: Cannot find service data"))
        assertTrue(out.contains("Try again"))
    }

    @Test
    fun throwableKeepsClassNameMessageAndFewFrames() {
        val boom = IllegalStateException("root was lost")
        val out = formatFailureReason(null, boom)!!
        assertTrue("class name", out.contains("java.lang.IllegalStateException"))
        assertTrue("message", out.contains("root was lost"))
        assertTrue("at most a couple of frames", out.split(" @ ").size - 1 <= 2)
        assertFalse("never a full stack", out.contains("\tat "))
    }

    @Test
    fun actualWinsOverThrowable() {
        val out = formatFailureReason("value 3 is not > 5", IllegalStateException("boom"))
        assertEquals("value 3 is not > 5", out)
    }

    @Test
    fun noCauseReportsNull() {
        assertNull(formatFailureReason(null, null))
        assertNull(truncateFailureReason(null))
        assertNull("blank is not a reason", truncateFailureReason("   \n\t "))
    }

    @Test
    fun failureReasonNeverRendersEmpty() {
        val none = TaskSnapshot.Failure(0L, null, null)
        assertEquals(FAILURE_REASON_NONE, none.reason)
        assertNotNull(none.reason)

        val withValue = TaskSnapshot.Failure(0L, "expected 1, got 2", "ignored stack")
        assertEquals("expected 1, got 2", withValue.reason)

        // A snapshot with no recorded failure must still answer (the dialog looks at it).
        assertEquals(FAILURE_REASON_NONE, TaskSnapshot("id", 0L).failureReason())
    }

    @Test
    fun snapshotFailureReasonPrefersTheFirstRecordedCause() {
        val snapshot = TaskSnapshot("id", 0L)
        snapshot.failures.add(TaskSnapshot.Failure(0L, "inner cause", null))
        snapshot.failures.add(TaskSnapshot.Failure(1L, "outer flow also failed", null))
        assertEquals("inner cause", snapshot.failureReason())
    }

    @Test
    fun longExceptionIsAlsoTruncated() {
        val deep = IllegalStateException("m".repeat(4000))
        val failure = TaskSnapshot.Failure(0L, null, deep.stackTraceToString())
        assertTrue(
            "the dialog must never receive an unbounded string, was ${failure.reason.length}",
            failure.reason.length <= MAX_FAILURE_REASON_CHARS + 60
        )
    }
}
