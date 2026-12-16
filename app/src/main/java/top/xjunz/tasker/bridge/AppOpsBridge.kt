/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.app.UiAutomationHidden
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.service.uiAutomation

/**
 * Sets per-app AppOps permission modes via the `appops` shell command,
 * which requires the privileged (Shizuku) process.
 *
 * Mode indices follow [R.array.app_ops_modes]:
 * 0 = do not modify, 1 = default, 2 = allow, 3 = deny, 4 = ignore, 5 = foreground only.
 *
 * @author xjunz 2024/11/10
 */
object AppOpsBridge {

    const val MODE_NOT_MODIFY = 0
    const val MODE_DEFAULT = 1
    const val MODE_ALLOW = 2
    const val MODE_DENY = 3
    const val MODE_IGNORE = 4
    const val MODE_FOREGROUND = 5

    private fun modeArg(mode: Int): String {
        return when (mode) {
            MODE_DEFAULT -> "default"
            MODE_ALLOW -> "allow"
            MODE_DENY -> "deny"
            MODE_IGNORE -> "ignore"
            MODE_FOREGROUND -> "foreground"
            else -> "default"
        }
    }

    /**
     * @param op the AppOps op name, e.g. "CAMERA", "SYSTEM_ALERT_WINDOW".
     * @return true when applied; [MODE_NOT_MODIFY] always returns true (no-op).
     */
    fun setMode(pkg: String, op: String, mode: Int): Boolean {
        if (mode == MODE_NOT_MODIFY) return true
        return execShell("appops set $pkg $op ${modeArg(mode)}")
    }

    /**
     * Reads the current mode for [op] of [pkg]; returns -1 on failure.
     */
    fun getMode(pkg: String, op: String): Int {
        val out = uiAutomation.casted<UiAutomationHidden>().executeShellCommandRwe(
            "appops get $pkg $op"
        )
        return try {
            val stdout = AutoCloseInputStream(out[1]).bufferedReader().readText()
            when {
                stdout.contains("allow") -> MODE_ALLOW
                stdout.contains("deny") -> MODE_DENY
                stdout.contains("ignore") -> MODE_IGNORE
                stdout.contains("foreground") -> MODE_FOREGROUND
                stdout.contains("default") -> MODE_DEFAULT
                else -> MODE_DEFAULT
            }
        } finally {
            out.forEach { it.close() }
        }
    }

    private fun execShell(cmd: String): Boolean {
        val out = uiAutomation.casted<UiAutomationHidden>().executeShellCommandRwe(cmd)
        return try {
            val stdErr = AutoCloseInputStream(out[2]).bufferedReader().readText()
            stdErr.isEmpty()
        } finally {
            out.forEach { it.close() }
        }
    }
}