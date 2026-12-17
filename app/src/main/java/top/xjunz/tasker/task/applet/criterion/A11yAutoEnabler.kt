/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import rikka.shizuku.Shizuku
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.service.A11yAutomatorService
import top.xjunz.tasker.service.OperatingMode

/**
 * Enables the accessibility service through Shizuku so that the floating
 * inspector (and screen capture) work in Shizuku mode without requiring
 * the user to manually open the accessibility settings.
 *
 * @author xjunz 2024/02/01
 */
object A11yAutoEnabler {

    private const val TAG = "A11yAutoEnabler"

    /**
     * Minimum interval between two forced restarts. A restart tears the service
     * down for a short window; doing it twice in a row (each caller seeing a
     * brief `null` instance) is what produced the "camera opened, service got
     * removed and re-added over and over" loop on Android 17.
     */
    private const val RESTART_COOLDOWN_MS = 30_000L

    /**
     * Down-window between "remove" and "re-add". Long enough for the system to
     * notice the removal, short enough to keep the event gap minimal (500ms used
     * to swallow the whole camera-launch window).
     */
    private const val RESTART_DOWN_WINDOW_MS = 150L

    /** Uptime (ms) of the last successful forced restart; 0 = never restarted. */
    @Volatile
    private var lastRestartAt = 0L

    /** True when the last [restartViaShizuku] call was skipped by the cooldown. */
    @Volatile
    private var lastRestartSkippedForCooldown = false

    /**
     * True when [isA11yRunning] kept returning false for [samples] consecutive
     * polls. A single `false` sample cannot be trusted: the instance
     * `WeakReference` is briefly cleared while the system (re)binds the service,
     * and any destructive action taken on that transient state makes it worse.
     *
     * @param samples how many consecutive `false` polls are required
     * @param intervalMs delay between two polls
     */
    fun confirmA11yDown(samples: Int = 3, intervalMs: Long = 400): Boolean {
        val count = samples.coerceAtLeast(1)
        for (i in 0 until count) {
            if (isA11yRunning()) return false
            if (i < count - 1) SystemClock.sleep(intervalMs)
        }
        return true
    }

    /** Remaining cooldown in ms, or 0 when a restart is currently allowed. */
    fun restartCooldownRemainingMs(): Long {
        if (lastRestartAt == 0L) return 0L
        val elapsed = SystemClock.uptimeMillis() - lastRestartAt
        return if (elapsed < 0L || elapsed >= RESTART_COOLDOWN_MS) 0L
        else RESTART_COOLDOWN_MS - elapsed
    }

    /** Whether the last [restartViaShizuku] call was skipped by the cooldown. */
    fun wasLastRestartSkippedForCooldown(): Boolean = lastRestartSkippedForCooldown

    private val a11yClassName: String
        get() = "${BuildConfig.APPLICATION_ID}/${A11yAutomatorService::class.java.name}"

    fun isA11yRunning(): Boolean {
        return A11yAutomatorService.get() != null
    }

    /**
     * Enables the accessibility service via Shizuku shell. Returns
     * immediately; poll [isA11yRunning] to check success.
     *
     * Only makes sure the service is present in the enabled list — if it is
     * already listed it will NOT be restarted, because removing/re-adding
     * disables the running service and tears down the floating assistant /
     * screenshot confirm overlay in the middle of user interaction.
     */
    fun enableViaShizuku() {
        if (isA11yRunning()) return
        // Force inspector mode so the service only provides the floating-bubble
        // context and does NOT register the resident-task scheduler — otherwise
        // it would execute resident tasks in the app process and conflict with
        // the privileged Shizuku service (duplicate + failing runs).
        A11yAutomatorService.FLAG_REQUEST_INSPECTOR_MODE = true
        if (!isAppProcess || !OperatingMode.CURRENT.isPrivileged) {
            TraceFileLog.log("$TAG: not privileged mode, skip")
            return
        }
        TraceFileLog.log("$TAG: enabling a11y via shizuku")
        runCatching {
            val cur = exec("settings get secure enabled_accessibility_services")?.trim()
            val target = a11yClassName
            // Never remove a listed service here: the service may actually be
            // running while isA11yRunning() briefly reports false (the instance
            // WeakReference is cleared), and force-restarting it would kill the
            // floating inspector / screenshot flow. Just add it if missing.
            val next = if (cur.isNullOrEmpty()) {
                target
            } else {
                val parts = cur.split(":")
                if (parts.contains(target)) {
                    TraceFileLog.log("$TAG: service already listed, keep as-is (no restart)")
                    cur
                } else {
                    "$cur:$target"
                }
            }
            exec("settings put secure enabled_accessibility_services \"$next\"")
            exec("settings put secure accessibility_enabled 1")
            TraceFileLog.log("$TAG: put done cur=[$cur] next=[$next]")
        }.onFailure {
            TraceFileLog.log("$TAG: enable failed - ${it.message}")
        }
    }

    /**
     * Forcefully removes and re-adds the accessibility service to make the
     * system restart it from scratch. Only call this when the service is truly
     * dead (e.g. [waitForA11y] timed out repeatedly) — it is disruptive, it
     * will tear down any running floating assistant / screenshot overlay.
     *
     * Guarded against self-inflicted restart loops:
     * * the service is re-checked first and the restart is skipped if it is alive,
     * * a [RESTART_COOLDOWN_MS] lockout prevents back-to-back restarts,
     * * the down window is only [RESTART_DOWN_WINDOW_MS] so few events are lost.
     */
    fun restartViaShizuku() {
        if (!isAppProcess || !OperatingMode.CURRENT.isPrivileged) {
            TraceFileLog.log("$TAG: not privileged mode, skip restart")
            logcat("$TAG: restart skipped (not privileged mode)")
            return
        }
        // Re-check before touching anything: the caller may have decided to
        // restart from a single stale `null` sample while the service is in fact
        // (re)binding. Removing it there is exactly the loop we are fixing.
        if (isA11yRunning()) {
            TraceFileLog.log("$TAG: a11y is running, skip forced restart")
            logcat("$TAG: restart skipped (a11y already running)")
            lastRestartSkippedForCooldown = false
            return
        }
        // The cooldown check must happen before ANY exec(): a single `settings
        // get` is already a shell round-trip, and more importantly no state may
        // change once we are inside the lockout window.
        val cooldownRemaining = restartCooldownRemainingMs()
        if (cooldownRemaining > 0L) {
            TraceFileLog.log("$TAG: restart skipped, cooldown remaining=${cooldownRemaining}ms")
            logcat("$TAG: restart skipped (cooldown remaining=${cooldownRemaining}ms)")
            lastRestartSkippedForCooldown = true
            return
        }
        lastRestartSkippedForCooldown = false
        TraceFileLog.log("$TAG: restarting a11y via shizuku (force)")
        logcat("$TAG: restart begin")
        runCatching {
            val cur = exec("settings get secure enabled_accessibility_services")?.trim()
            val target = a11yClassName
            val without = cur?.split(":")?.filter { it != target }?.joinToString(":") ?: ""
            exec("settings put secure enabled_accessibility_services \"$without\"")
            exec("settings put secure accessibility_enabled 0")
            logcat("$TAG: restart removed service, down window=${RESTART_DOWN_WINDOW_MS}ms")
            Thread.sleep(RESTART_DOWN_WINDOW_MS)
            exec("settings put secure accessibility_enabled 1")
            val reAdd = if (without.isEmpty()) target else "$without:$target"
            exec("settings put secure enabled_accessibility_services \"$reAdd\"")
            exec("settings put secure accessibility_enabled 1")
            // Only a restart that actually ran arms the cooldown; record it
            // before the log line so the guard is already in place.
            lastRestartAt = SystemClock.uptimeMillis()
            TraceFileLog.log("$TAG: restarted, without=[$without] reAdd=[$reAdd]")
            logcat("$TAG: restart done in ${RESTART_DOWN_WINDOW_MS}ms, cooldown=${RESTART_COOLDOWN_MS}ms")
        }.onFailure {
            // A failed restart may still have removed the service; arm the
            // cooldown so we do not immediately retry into the same failure.
            lastRestartAt = SystemClock.uptimeMillis()
            TraceFileLog.log("$TAG: restart failed - ${it.message}")
            logcat("$TAG: restart failed - ${it.message}")
        }
    }

    fun waitForA11y(timeoutMills: Long = 3000): Boolean {
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start <= timeoutMills) {
            if (isA11yRunning()) return true
            SystemClock.sleep(100)
        }
        return isA11yRunning()
    }

    // 通过 Root 或 Shizuku 执行命令并返回标准输出
    private fun exec(command: String): String? {
        if (OperatingMode.CURRENT == OperatingMode.Root) {
            return runCatching {
                Shell.cmd(command).exec().out.joinToString("\n")
            }.getOrNull()
        }
        return runCatching {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java,
                Array<String>::class.java, String::class.java
            )
            method.isAccessible = true
            val p = method.invoke(null, arrayOf("sh", "-c", command), null, null) as? Process
                ?: return null
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out
        }.getOrNull()
    }
}