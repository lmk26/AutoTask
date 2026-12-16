/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.shared.trace

import android.util.Log
import top.xjunz.shared.BuildConfig

/**
 * @author xjunz 2022/07/14
 */

private const val DEF_LOGCAT_TAG = "AutomatorTrace"

/**
 * Minimum gap between two trace.log summaries of the *same* throwable kind + throw site.
 *
 * [logcatStackTrace] is called from code that can run on a hot path — a poll loop ticking
 * once per second, a per-event dispatcher, a scheduler retry. Before this, every one of those
 * exceptions wrote to logcat only, so a fault repeating every second was invisible in an
 * exported log *and* harmless to the buffer; once the summary line is persisted, that same
 * fault would append a line per second and push the interesting lines out of the 3h/4MB
 * window. This is the same lesson [TraceFileLog] already learned for [logcat]: filter at the
 * source, because the file is the artefact a user can actually send.
 */
private const val STACK_SUMMARY_INTERVAL_MILLS = 60_000L

/**
 * Upper bound on the per-signature bookkeeping, so a process that throws thousands of
 * *distinct* exceptions cannot grow this map without limit.
 */
private const val STACK_SUMMARY_MAX_SIGNATURES = 64

/**
 * First stack frame worth naming: the first that is not part of the language/library plumbing
 * (`java.`, `android.`, `kotlin.`, `dalvik.`, `com.android.`, …).
 *
 * This is what makes the summary answer "who threw it" — `SecurityException` alone does not,
 * `SystemEventDispatcher.onRegistered` does.
 */
private fun Throwable.firstBusinessFrame(): String {
    return stackTrace.firstOrNull { frame ->
        val cls = frame.className
        !(cls.startsWith("java.") || cls.startsWith("javax.") ||
                cls.startsWith("android.") || cls.startsWith("androidx.") ||
                cls.startsWith("kotlin.") || cls.startsWith("kotlinx.") ||
                cls.startsWith("dalvik.") || cls.startsWith("com.android.") ||
                cls.startsWith("sun.") || cls.startsWith("libcore."))
    }?.let { "${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
        ?: "<no business frame>"
}

/**
 * Signature the summary is deduplicated on: throwing class + throw site. Deliberately *not* the
 * message — a message carrying a changing value (a path, an id) would slip past the throttle.
 */
private fun Throwable.traceSummaryKey(frame: String): String {
    return "${javaClass.name}@$frame"
}

/**
 * Whether a summary for [key] may be written now, recording the write when it is (and, when a
 * summary was suppressed, reporting the count once the window reopens, so "it only logged once"
 * and "it stopped happening" stay distinguishable).
 */
private fun shouldEmitStackSummary(key: String): Pair<Boolean, Int> {
    val now = System.currentTimeMillis()
    synchronized(stackSummaryLog) {
        val slot = stackSummaryLog[key]
        if (slot != null && now - slot.at < STACK_SUMMARY_INTERVAL_MILLS) {
            slot.suppressed++
            return false to 0
        }
        val suppressed = slot?.suppressed ?: 0
        if (slot == null && stackSummaryLog.size >= STACK_SUMMARY_MAX_SIGNATURES) {
            stackSummaryLog.clear()
        }
        stackSummaryLog[key] = StackSummarySlot(now)
        return true to suppressed
    }
}

private class StackSummarySlot(val at: Long) {
    var suppressed: Int = 0
}

private val stackSummaryLog = HashMap<String, StackSummarySlot>()

fun logcat(any: Any?, priority: Int = Log.INFO, tag: String = DEF_LOGCAT_TAG) {
    Log.println(priority, tag, any.toString())
    // Mirror to the file log too, so task/event diagnostics reach trace.log
    // in both the app and privileged processes. Filtered: only task-decision
    // lines are persisted (see TraceFileLog.PERSIST_KEYS), because a full
    // mirror would push the interesting lines out of the 3h/4MB window within
    // minutes — the exact loss this file exists to prevent.
    TraceFileLog.mirrorFromLogcat("$tag: $any")
}

fun debugLogcat(any: Any?, tag: String = DEF_LOGCAT_TAG) {
    if (BuildConfig.DEBUG) {
        Log.println(Log.DEBUG, tag, any.toString())
    }
}

/**
 * Logs the full stack to logcat **and** persists a one-line summary of it.
 *
 * logcat is a rotating buffer that a bugreport or a later export no longer carries, so a
 * background process failing silently was unreportable: the exact shape of this project's
 * "triggers stopped firing and nothing says why". The summary goes through [logcat] so it lands
 * in trace.log (subject to [TraceFileLog]'s filter and budget).
 *
 * Only the first line is persisted — a full stack per occurrence would flush the window even at
 * a low repeat rate. Repeats of the same class + throw site are throttled to one line per
 * [STACK_SUMMARY_INTERVAL_MILLS], with the suppressed count reported on the next accepted line.
 */
fun Throwable.logcatStackTrace() {
    Log.e(DEF_LOGCAT_TAG, Log.getStackTraceString(this))
    val frame = firstBusinessFrame()
    val (emit, suppressed) = shouldEmitStackSummary(traceSummaryKey(frame))
    if (!emit) return
    val suppressedNote = if (suppressed > 0) ", +$suppressed suppressed" else ""
    logcat(
        "StackTrace: ${javaClass.name}: ${message ?: "<no message>"} at $frame$suppressedNote",
        Log.ERROR
    )
}

fun <V> V.logit(priority: Int = Log.INFO, tag: String = DEF_LOGCAT_TAG): V {
    logcat(this, priority, tag)
    return this
}
