/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log sink for the privileged (:service) process. That process runs as
 * shell, which can append to the app's external files dir on this device,
 * so it writes straight into the SAME trace.log the app process uses —
 * every diagnostic lands in one file the user can reach. Trimmed to the
 * tail half once it exceeds [MAX_SIZE_BYTES]. Gated by the "debug log to
 * local" switch.
 */
object PrivilegedTraceLog {

    private const val MAX_SIZE_BYTES = 2 * 1024 * 1024

    private val lock = Any()

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private val traceFile: File by lazy {
        File("/sdcard/Android/data/${BuildConfig.APPLICATION_ID}/files/trace.log")
    }

    fun log(message: String) {
        if (!TraceFileLog.enabled) return
        synchronized(lock) {
            try {
                if (traceFile.length() > MAX_SIZE_BYTES) {
                    val bytes = traceFile.readBytes()
                    traceFile.writeBytes(
                        bytes.copyOfRange(
                            maxOf(0, bytes.size - MAX_SIZE_BYTES / 2),
                            bytes.size
                        )
                    )
                }
                traceFile.appendText("${timeFormat.format(Date())} $message\n")
            } catch (_: Throwable) {}
        }
    }
}
