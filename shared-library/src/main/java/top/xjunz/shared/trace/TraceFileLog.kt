/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.shared.trace

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirrors [logcat] into a plain-text file under the app's external files
 * directory, so diagnostics survive both logcat buffer rotation and a
 * bugreport that only carries the system buffer.
 *
 * Three things make the file usable *after the fact* — the "phone rang and the
 * task did not run" case, where the only evidence is what was written before
 * the user could react:
 *
 *  1. Every line starts with `yyyy-MM-dd HH:mm:ss.SSS` ([TIMESTAMP_PATTERN]), so
 *     both the exporter and the trimmer can date individual lines.
 *  2. The file is kept inside a rolling window ([retentionHours], 3h or 6h).
 *     Trimming runs on a private single-thread executor — never on the caller,
 *     so a task's critical path and the UI never block on file IO — and it is
 *     triggered by bytes appended plus once at [init], so no user action is
 *     needed. A hard byte cap ([MAX_FILE_BYTES]) is the real bound: retention
 *     alone cannot bound a file whose window is dense.
 *  3. Volume is filtered at the source. [log] is the curated entry point used by
 *     explicit call sites (screenshots, audio, action registry …) and always
 *     writes. [mirrorFromLogcat] is what [logcat] uses; it admits only
 *     task-decision lines ([PERSIST_KEYS]) within a per-second budget, because
 *     mirroring the whole logcat stream would flush the interesting lines out of
 *     a 3h/4MB window within minutes — the exact loss this file exists to stop.
 *
 * Write failures are swallowed; this helper must never crash the app.
 *
 * @author xjunz 2024/02/01
 */
object TraceFileLog {

    private const val TAG = "TraceFileLog"

    private const val FILE_NAME = "trace.log"

    /** Timestamp prefix of every written line; fixed width, lexicographically sortable. */
    const val TIMESTAMP_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS"

    /** Width of [TIMESTAMP_PATTERN] output, i.e. the offset of the first payload char. */
    const val TIMESTAMP_LENGTH = 23

    const val RETENTION_3_HOURS = 3
    const val RETENTION_6_HOURS = 6

    /**
     * Hard upper bound of trace.log. Once exceeded, the trimmer keeps only the
     * newest [TRIM_TARGET_BYTES] worth of whole lines, so the file is bounded
     * even when the 3h/6h window itself is dense.
     */
    const val MAX_FILE_BYTES = 4 * 1024 * 1024

    /** Low-water mark a trim rewrites down to, so trims stay infrequent. */
    const val TRIM_TARGET_BYTES = 2 * 1024 * 1024

    /** Prune after this many appended bytes. This is the only trigger on the write path. */
    private const val PRUNE_TRIGGER_BYTES = 512 * 1024

    /** Ceiling for mirrored logcat lines; protects both the file and the battery. */
    private const val MAX_MIRROR_LINES_PER_SECOND = 200

    /**
     * Substrings that make a `logcat()` line worth keeping for the "why did my
     * resident task not run" question. Everything else stays logcat-only.
     */
    private val PERSIST_KEYS = arrayOf(
        // Task judgement: the four facts the user actually needs to see.
        "PkgEnteredFilter:", "ResidentTaskScheduler:", "ForegroundEntryGate",
        "ForegroundEntryState", "A11yEventDispatcher:",
        // Event-dispatch verdicts. These are the only lines that answer "why did my trigger not
        // fire at all?" from an exported log, and none of them is per-tick: NetworkDispatcher and
        // SystemEventDispatcher log only a *state transition* (plus a one-shot "unavailable"
        // line), so they stay quiet at the 1s poll cadence and cannot flush the window.
        // SystemEventDispatcher additionally writes a once-per-minute heartbeat
        // ("tick #N screen=… keyguard=… battery=… charging=… src=…"), which is 60 lines/hour
        // against a 4MB/3h window — free — and is the first thing to read when a screen/keyguard/
        // charging trigger does not fire, because it records the samples themselves, not just the
        // transitions between them.
        // BluetoothLinkReceiver is one line per ACL connect/disconnect.
        "NetworkDispatcher:", "SystemEventDispatcher:", "KeyguardManagerBridge:",
        "BluetoothLinkReceiver:",
        // Bluetooth link queries: the ONLY evidence that distinguishes "the phone is not
        // connected to any Bluetooth device" from "this process cannot read the Bluetooth
        // service at all". Those two states used to be indistinguishable in an exported log
        // (every failure was swallowed and returned an empty set, so the condition was
        // silently false), which is exactly why the 2.2 report took a full round to diagnose.
        // Emitted at most once per minute by the throttle in BluetoothLinkQuery, and once per
        // suppressed condition evaluation, so it cannot flush the 3h window.
        "BluetoothLinkQuery:", "BluetoothConnectionCache:",
        // Version + operating mode + SDK at service startup. Without this, "which build is
        // running?" had to be inferred from which diagnostic prefixes were *absent* from an
        // export, which is only valid if the emitting code ran at all — the exact doubt this
        // round started from. One line per service connection.
        "A11yAutomatorService:", "Privileged service started",
        // Which source answered a battery condition ("charging from battery property …" /
        // "… from sysfs" / "… unavailable in this process"). One line per *change* of source, so
        // it cannot flood the window, and it is the only evidence that distinguishes "the device
        // is not charging" from "this process cannot tell" in an exported log.
        "BatteryManagerBridge:",
        // Which applet a run actually failed at, and whether the event gate was the blocker.
        // This is the one line that survives the trace purge on a gate-stalled failure.
        "XTask: failure at",
        // Which action a successful run actually performed. The success path clears the
        // fine-grained trace buffer, so without this line "did the click happen?" is
        // unanswerable from an exported log. Actions only (never conditions), and still subject
        // to the per-second budget below, so a hot task cannot flush the window.
        "XTask: action done",
        // Gesture recording: the only way to tell "recorder was dead" from "dispatch failed".
        "GestureRecorder:", "InspectorViewOverlay:", "GestureCtrl:",
        // Task lifecycle markers emitted by the scheduler's state listener.
        "******** ", "-------- ", "Started[",
        "Failure", "Error", "Cancelled",
        // Crash/exception payloads written by logTrace().
        "E: ",
        // One-line summary of an exception logged by `Throwable.logcatStackTrace()`. The full
        // stack stays logcat-only (a bugreport no longer carries it), and this prefix is emitted
        // at most once per throw-site per minute by the throttle in Logger.kt — without both
        // halves, a fault repeating on the 1s poll would append a line every second.
        "StackTrace: ",
        // Manual-trigger bubbles decide "is this app one of my tasks" every second.
        "ManualTriggerManager: state change", "ManualTriggerManager: matched",
        // Explicit "we could not do X" diagnostics.
        "failed", "Failed", "skip ", "Skip "
    )

    /** Maps any stored preference value onto the two supported windows. */
    fun normalizedRetention(hours: Int): Int {
        return if (hours == RETENTION_6_HOURS) RETENTION_6_HOURS else RETENTION_3_HOURS
    }

    @Volatile
    private var logFile: File? = null

    /**
     * Master switch for local file logging, driven by the "write debug logs to
     * local" setting. Off by default: nothing is written — and nothing is
     * forwarded over the binder — until the user opts in.
     */
    @Volatile
    var enabled: Boolean = false

    /**
     * Optional sink that forwards log lines to another process (e.g. the
     * Shizuku/KSU user service pushes lines to the app process over binder,
     * because it has no supplementary groups and cannot write the app's
     * external files dir — open /sdcard/Android/data/<pkg>/ returns EACCES).
     * When set, file writes are skipped and every line goes through here.
     */
    @Volatile
    var forwarder: ((String) -> Unit)? = null

    /** Rolling window, 3h or 6h, driven by the "日志保留时长" setting. */
    @Volatile
    var retentionHours: Int = RETENTION_3_HOURS

    /**
     * Escape hatch: when true, [mirrorFromLogcat] admits every line instead of
     * only [PERSIST_KEYS]. Off by default — see the class comment for why.
     */
    @Volatile
    var persistAll: Boolean = false

    /** Indirection so tests can backdate lines instead of touching the wall clock. */
    internal var timeSource: () -> Long = { System.currentTimeMillis() }

    private val writeLock = Any()

    private val timestampFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US)
    }

    private val pruneExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "trace-prune").apply { isDaemon = true }
    }

    private val pruneScheduled = AtomicBoolean(false)

    /** Open appender; kept alive so a burst does not pay open/close per line. */
    private var appender: FileOutputStream? = null

    private var bytesSincePrune = 0L

    private var mirrorWindowStart = 0L

    private var mirrorWindowCount = 0

    private var mirrorDropped = 0

    fun init(dir: File) {
        val file = File(dir, FILE_NAME)
        synchronized(writeLock) {
            closeAppenderLocked()
            logFile = file
            bytesSincePrune = 0
            mirrorWindowStart = 0
            mirrorWindowCount = 0
            mirrorDropped = 0
        }
        // Startup housekeeping: a device that was off overnight must not keep
        // yesterday's content. Runs off the caller thread.
        schedulePrune()
    }

    /** The file backing this log, or null before [init]. */
    fun logFileOrNull(): File? = synchronized(writeLock) { logFile }

    /** [retentionHours] with any out-of-range value collapsed to a supported window. */
    val effectiveRetentionHours: Int get() = normalizedRetention(retentionHours)

    /**
     * Curated entry point: always written (subject to [enabled]). Used by
     * explicit call sites that already decided the line matters, and by the
     * binder sink in the app process for lines the privileged process filtered.
     */
    fun log(message: String) {
        if (!enabled) return
        val line = "${timestampFormat.get()!!.format(Date(timeSource()))} $message\n"
        writeLine(line)
    }

    /**
     * Filtered mirror of `logcat()`. Admits [PERSIST_KEYS] only (unless
     * [persistAll]) and at most [MAX_MIRROR_LINES_PER_SECOND] lines per second;
     * overflow is counted and reported as one "(dropped N)" line when the burst
     * ends, so a hot loop cannot silently erase the window.
     */
    fun mirrorFromLogcat(message: String) {
        if (!enabled) return
        if (!persistAll && !isPersisted(message)) return
        if (!acquireMirrorBudget()) {
            synchronized(writeLock) { mirrorDropped++ }
            return
        }
        val dropped = synchronized(writeLock) {
            val d = mirrorDropped
            mirrorDropped = 0
            d
        }
        if (dropped > 0) log("($dropped continued lines dropped by the per-second budget)")
        log(message)
    }

    /** True when [message] carries a task-decision marker worth persisting. */
    fun isPersisted(message: String): Boolean {
        for (key in PERSIST_KEYS) {
            if (message.contains(key)) return true
        }
        return false
    }

    private fun acquireMirrorBudget(): Boolean = synchronized(writeLock) {
        val now = timeSource()
        if (now - mirrorWindowStart >= 1000L) {
            mirrorWindowStart = now
            mirrorWindowCount = 0
        }
        if (mirrorWindowCount >= MAX_MIRROR_LINES_PER_SECOND) return false
        mirrorWindowCount++
        true
    }

    private fun writeLine(line: String) {
        val bytes = line.toByteArray()
        forwarder?.let { fwd ->
            try { fwd(line.trimEnd('\n')) } catch (_: Throwable) {}
            return
        }
        val needPrune = synchronized(writeLock) {
            val file = logFile ?: return
            try {
                var out = appender
                if (out == null) {
                    file.parentFile?.mkdirs()
                    out = FileOutputStream(file, true)
                    appender = out
                }
                out.write(bytes)
                out.flush()
                bytesSincePrune += bytes.size
            } catch (t: Throwable) {
                closeAppenderLocked()
                Log.e(TAG, "write failed: ${t.message}")
                return
            }
            bytesSincePrune >= PRUNE_TRIGGER_BYTES
        }
        if (needPrune) schedulePrune()
    }

    fun Throwable.logTrace() {
        log("E: ${this.stackTraceToString()}")
    }

    /**
     * Drops everything outside the retention window (and everything beyond
     * [MAX_FILE_BYTES]) synchronously. The exporter calls this so the shared
     * file is already trimmed; tests call it to get a deterministic point.
     */
    fun pruneNow() {
        val file = synchronized(writeLock) { logFile } ?: return
        prune(file)
    }

    /**
     * Blocks until every prune queued so far has finished. Test-only: the
     * single-thread executor is FIFO, so a no-op task submitted after the queued
     * prunes completes last.
     */
    internal fun awaitIdle(timeoutMs: Long): Boolean {
        return runCatching {
            pruneExecutor.submit(Callable { }).get(timeoutMs, TimeUnit.MILLISECONDS)
            true
        }.getOrDefault(false)
    }

    /**
     * Schedules a prune on the private executor. Triggered by appended bytes (so
     * a burst is capped promptly) and once at [init]; never by the caller, and
     * coalesced so at most one run is queued.
     */
    private fun schedulePrune() {
        if (!pruneScheduled.compareAndSet(false, true)) return
        runCatching {
            pruneExecutor.execute {
                try {
                    synchronized(writeLock) { logFile }?.let { prune(it) }
                } catch (t: Throwable) {
                    Log.e(TAG, "prune failed: ${t.message}")
                } finally {
                    pruneScheduled.set(false)
                }
            }
        }.onFailure { pruneScheduled.set(false) }
    }

    private fun prune(file: File) {
        synchronized(writeLock) {
            val before = if (file.exists()) file.length() else 0L
            if (before <= 0L) {
                bytesSincePrune = 0
                return
            }
            val cutoff = timeSource() - effectiveRetentionHours * 3600_000L
            val windowed = try {
                readAndFilter(file, cutoff)
            } catch (t: Throwable) {
                Log.e(TAG, "prune read failed: ${t.message}")
                return
            }
            // Retention is not by itself a bound: also keep only the newest tail.
            val payload = if (windowed.size > MAX_FILE_BYTES) {
                tailOfLines(windowed, TRIM_TARGET_BYTES)
            } else {
                windowed
            }
            if (payload.size == before.toInt()) {
                // Nothing dropped by either rule: skip the rewrite entirely.
                bytesSincePrune = 0
                return
            }
            closeAppenderLocked()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            try {
                tmp.writeBytes(payload)
                if (!tmp.renameTo(file)) {
                    file.delete()
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "prune write failed: ${t.message}")
                try { tmp.delete() } catch (_: Throwable) {}
            }
            bytesSincePrune = 0
            Log.println(
                Log.DEBUG, TAG,
                "pruned trace.log ${before}B -> ${if (file.exists()) file.length() else 0L}B " +
                        "window=${effectiveRetentionHours}h"
            )
        }
    }

    /** Last [budget] bytes of [source], starting at a line boundary. */
    private fun tailOfLines(source: ByteArray, budget: Int): ByteArray {
        val start = maxOf(0, source.size - budget)
        if (start == 0) return source
        val head = String(source, start, source.size - start, Charsets.UTF_8)
        val nl = head.indexOf('\n')
        return (if (nl >= 0) head.substring(nl + 1) else head).toByteArray()
    }

    /**
     * Keeps lines whose timestamp is at or after [cutoff]. Lines without a
     * parseable prefix (stack-trace continuations, and the "(dropped N)" note)
     * belong to the preceding entry and inherit its verdict.
     */
    private fun readAndFilter(file: File, cutoff: Long): ByteArray {
        val format = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US)
        val out = StringBuilder()
        var keepCurrent = true
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val ts = parseTimestamp(format, line)
                if (ts != null) keepCurrent = ts >= cutoff
                if (keepCurrent) out.append(line).append('\n')
            }
        }
        return out.toString().toByteArray()
    }

    private fun parseTimestamp(format: SimpleDateFormat, line: String): Long? {
        if (line.length <= TIMESTAMP_LENGTH) return null
        if (line[TIMESTAMP_LENGTH] != ' ') return null
        val head = line.substring(0, TIMESTAMP_LENGTH)
        return runCatching { format.parse(head)?.time }.getOrNull()
    }

    private fun closeAppenderLocked() {
        try { appender?.close() } catch (_: Throwable) {}
        appender = null
    }
}