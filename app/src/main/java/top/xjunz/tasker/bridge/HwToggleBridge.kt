/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.app.UiAutomationHidden
import android.content.Context
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import rikka.shizuku.SystemServiceHelper
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.ktx.execShellCmd
import top.xjunz.tasker.service.currentService
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.task.runtime.PrivilegedTraceLog

/**
 * Hardware toggles (wifi/bluetooth) that require shell privileges.
 * These must run in the privileged (Shizuku) process.
 *
 * @author xjunz 2024/11/10
 */
object HwToggleBridge {

    private fun execShell(cmd: String): Boolean {
        val out = uiAutomation.casted<UiAutomationHidden>().executeShellCommandRwe(cmd)
        try {
            val stdErr = out[2]
            val err = AutoCloseInputStream(stdErr).bufferedReader().readText()
            return err.isEmpty()
        } finally {
            out.forEach { it.close() }
        }
    }

    fun setWifiEnabled(enabled: Boolean): Boolean {
        return execShell(if (enabled) "svc wifi enable" else "svc wifi disable")
    }

    fun setBluetoothEnabled(enabled: Boolean): Boolean {
        return execShell(if (enabled) "svc bluetooth enable" else "svc bluetooth disable")
    }

    /**
     * The package currently in the foreground, or `null` when it cannot be read.
     *
     * Used by 「清理后台」 to spare the app the user is actually looking at. Deliberately a thin
     * wrapper over the existing engine API instead of a new implementation: `getCurrentPackage()`
     * is what the rest of the app already trusts, and in the privileged (Shizuku) process it
     * resolves the package as `uiAutomation.rootInActiveWindow` with the dispatcher's cached
     * component as the fallback — the same source `SwitchToPreviousAppAction` treats as
     * authoritative, so the two agree on "who is in front".
     *
     * Everything is guarded: an unreadable foreground must degrade to "protect nothing" rather
     * than make the action fail.
     */
    fun currentForegroundPackage(): String? {
        return runCatching {
            currentService.getCurrentPackage()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Kills background processes of third-party apps (the "clear background
     * tasks" action), excluding this app's own processes. Using `am kill-all`
     * would also kill this app's own `:service` privileged process (a
     * background Shizuku user service), which crashed the task. Instead we
     * enumerate third-party packages via PackageManager and force-stop each
     * one, skipping this app.
     *
     * [whitelist] holds package names that must survive the sweep (the user's
     * 「排除的应用」 plus the current foreground app when 「保护当前应用」 is on).
     * Matching is exact on the package name as printed by `pm list packages -3`
     * (`package:` stripped), so it is case-sensitive and never matches a
     * process/class name such as `com.foo:remote`.
     *
     * Force-stop goes through the Shizuku ActivityManager binder (like
     * ActivityManagerBridge.forceStopPackage) rather than `am force-stop` on
     * the shell channel: the shell uid lacks FORCE_STOP_PACKAGES and the
     * command silently fails there.
     */
    fun killBackground(whitelist: Set<String> = emptySet()): Boolean {
        val selfPkg = BuildConfig.APPLICATION_ID
        // Enumerate third-party packages with `pm` via Runtime.exec. The two
        // approaches that failed:
        //  - UiAutomation.executeShellCommandRwe returned empty from the
        //    privileged process;
        //  - PackageManager via App.instance returns nothing because
        //    App.instance is null here (the Shizuku user service never runs
        //    Application.onCreate).
        // The privileged process runs as shell uid, which can execute `pm`.
        val pkgs = runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "pm list packages -3"))
            val lines = proc.inputStream.bufferedReader().readLines()
            val err = proc.errorStream.bufferedReader().readText()
            if (lines.isEmpty()) privLog("killBackground: pm returned empty, stderr=[$err]")
            proc.waitFor()
            lines.map { it.removePrefix("package:") }
                .filter { it.isNotBlank() && it != selfPkg && it !in whitelist }
        }.onFailure { privLog("killBackground: enumerate failed - ${it.message}") }
            .getOrDefault(emptyList())
        privLog("killBackground: enumerated ${pkgs.size} third-party packages (exclude $selfPkg, whitelist=${whitelist.size})")
        var ok = true
        var failed = 0
        for (pkg in pkgs) {
            val result = runCatching {
                SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                    .execShellCmd("force-stop", pkg)
                true
            }.getOrDefault(false)
            if (!result) failed++
            ok = result && ok
        }
        privLog("killBackground: done ok=$ok packages=${pkgs.size} failed=$failed")
        return ok && pkgs.isNotEmpty()
    }

    private fun privLog(message: String) {
        logcat(message)
        PrivilegedTraceLog.log(message)
    }
}