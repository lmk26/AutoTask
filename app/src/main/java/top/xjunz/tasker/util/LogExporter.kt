/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.util

import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.app
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the shareable copy of trace.log for the "导出日志" setting.
 *
 * The log is copied (not moved) into the FileProvider-served cache dir, so the
 * running app keeps writing to the original while the user shares the snapshot.
 * The copy is already inside the retention window because [TraceFileLog.pruneNow]
 * runs first, and a short header records what window the recipient is looking at
 * — otherwise a 3h file is indistinguishable from "the app logged nothing".
 *
 * No credentials ever reach this file: the only preference holding a secret is
 * the AI API key, which is stored encrypted through `SecretStore` and is never
 * passed to the logger. [redactSecrets] is a belt-and-braces second pass in case
 * a future call site logs a `key=`-shaped value.
 */
object LogExporter {

    /** File name suffix shared with the strings resource (`log_export_file_name`). */
    private const val EXPORT_PREFIX = "trace-"

    /**
     * Prepares a shareable snapshot and returns it, or null when there is
     * nothing to export (logging disabled, no file yet, or an empty window).
     *
     * Must be called off the main thread: it prunes and copies the file.
     */
    fun buildShareableCopy(retentionHours: Int): File? {
        if (!TraceFileLog.enabled) return null
        val source = TraceFileLog.logFileOrNull() ?: return null
        if (!source.exists()) return null
        // Trim first so the recipient never gets lines the user's own window says
        // should already be gone.
        TraceFileLog.pruneNow()
        val body = runCatching { source.readText() }.getOrNull() ?: return null
        if (body.isBlank()) return null
        // FileProvider only serves cache/share/ (see res/xml/file_paths.xml), and this
        // is the same directory the task-archive share path already uses.
        val dir = app.getSharedFileCacheDir().apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val target = File(dir, "$EXPORT_PREFIX$stamp.log")
        val header = buildString {
            appendLine("AutoTask trace log")
            appendLine("exported_at=${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("retention=${retentionHours}h")
            appendLine("format=<timestamp> <tag>: <message>")
            appendLine("----- begin -----")
        }
        target.writeText(header + redactSecrets(body))
        return target
    }

    /**
     * Masks `key=value` / `token: value` shapes. The current logger never emits
     * them; this exists so a future careless call site cannot leak a credential
     * into a file the user forwards to a stranger.
     */
    internal fun redactSecrets(text: String): String {
        return SECRET_PATTERN.replace(text) { m ->
            "${m.groupValues[1]}=<redacted>"
        }
    }

    private val SECRET_PATTERN = Regex(
        "(?i)\\b(api[_-]?key|token|secret|password|passwd|authorization)\\s*[=:]\\s*\\S+"
    )
}