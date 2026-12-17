/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.app.ActivityManager
import android.app.UiAutomationHidden
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import rikka.shizuku.SystemServiceHelper
import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.app
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.ktx.execShellCmd
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.uiAutomation

/**
 * @author xjunz 2022/11/15
 */
object ActivityManagerBridge {

    fun forceStopPackage(pkgName: String) {
        SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
            .execShellCmd("force-stop", pkgName)
    }

    fun startComponent(componentName: ComponentName, reorderToFront: Boolean = false) {
        if (isAppProcess) {
            var flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (reorderToFront) {
                flags = flags or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            }
            app.startActivity(Intent().setComponent(componentName).addFlags(flags))
        } else {
            SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                .execShellCmd("start", "-n", componentName.flattenToString())
        }
    }

    fun startComponent(componentName: String) {
        PremiumMixin.ensurePremium()
        if (isAppProcess) {
            app.startActivity(
                Intent().setComponent(ComponentName.unflattenFromString(componentName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } else {
            SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                .execShellCmd("start", "-n", componentName)
        }
    }

    /**
     * Moves the given package to the front. If it is not running, it is simply launched.
     *
     * @return whether the launch intent could be resolved.
     */
    fun movePackageToFront(pkgName: String): Boolean {
        val component = PackageManagerBridge.getLaunchIntentFor(pkgName)?.component ?: return false
        try {
            startComponent(component, reorderToFront = true)
        } catch (_: Throwable) {}
        return true
    }

    /**
     * Executes the given shell command and returns what it prints to stdout. Returns an empty
     * string when the command could not be executed, e.g. when the automation service is not
     * running.
     */
    fun execShellForOutput(vararg args: String): String {
        return runCatching {
            val command = args.joinToString(" ")
            val out = uiAutomation.casted<UiAutomationHidden>().executeShellCommandRwe(command)
            try {
                AutoCloseInputStream(out[1]).bufferedReader().use { it.readText() }
            } finally {
                out.forEach { descriptor ->
                    try { descriptor.close() } catch (_: Throwable) {}
                }
            }
        }.getOrDefault("")
    }

    /**
     * Whether any process of the given package is alive.
     */
    fun isPackageRunning(pkgName: String): Boolean {
        val pid = execShellForOutput("pidof", pkgName).trim()
        if (pid.isNotEmpty()) return true
        val processes = execShellForOutput("ps", "-A")
        if (processes.isNotEmpty()) {
            val running = processes.lineSequence().any { line ->
                val columns = line.trim().split(WHITESPACES)
                columns.size > 1 && columns.last() == pkgName
            }
            if (running) return true
            // `ps` succeeded and the package is absent from it, no need to query ActivityManager.
            if (processes.contains("PID")) return false
        }
        if (!isAppProcess) return false
        return runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.any { it.processName == pkgName } == true
        }.getOrDefault(false)
    }

    /**
     * Whether the given package appears in the recent tasks list.
     */
    fun isPackageInRecents(pkgName: String): Boolean {
        val dump = execShellForOutput("dumpsys", "activity", "recents")
        return dump.isNotEmpty() && dump.contains("$pkgName/")
    }

    private val WHITESPACES = Regex("\\s+")

    /**
     * 把一个已经运行的应用任务带到前台（需要特权进程）。
     */
    fun moveAppToFront(pkgName: String): Boolean {
        return if (isAppProcess) {
            false
        } else {
            runCatching {
                SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                    .execShellCmd("task", "move-to-front", pkgName)
            }.isSuccess
        }
    }

    /**
     * 把指定应用的**已存在任务**提到前台（`am task move-to-front`）。
     *
     * Unlike [moveAppToFront] this waits for the command to finish: it goes through
     * [execShellForOutput], which blocks on the shell command's stdout, instead of
     * `execShellCmd`'s fire-and-forget binder call. Callers still verify the actual foreground
     * package afterwards, because a command that "succeeded" is not proof that the switch landed.
     *
     * @return `true` when the command could be executed without throwing. This says nothing about
     *         whether the task moved — that is the caller's verification step.
     */
    fun moveAppTaskToFrontBlocking(pkgName: String): Boolean {
        return execShellForOutput("am", "task", "move-to-front", pkgName).isNotEmpty()
    }

    /**
     * 用 shell 命令启动 Activity（需要特权进程）。当 Context.startActivity() 抛
     * SecurityException 时作为兜底。
     */
    fun startActivityViaShell(intent: Intent): Boolean {
        return runCatching {
            val args = mutableListOf("start")
            intent.action?.let { args.add("-a"); args.add(it) }
            intent.data?.let { args.add("-d"); args.add(it.toString()) }
            intent.component?.let { args.add("-n"); args.add(it.flattenToString()) }
            intent.`package`?.let { args.add("-p"); args.add(it) }
            SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                .execShellCmd(*args.toTypedArray())
        }.isSuccess
    }

    /**
     * 把应用启动到前台（阻塞版本）：`am start -n <component>` 走 [execShellForOutput]，
     * 命令执行完才返回。
     */
    fun startPackageBlocking(pkgName: String): Boolean {
        val component = PackageManagerBridge.getLaunchIntentFor(pkgName)?.component ?: return false
        return execShellForOutput("am", "start", "-n", component.flattenToString()).isNotEmpty()
    }

    /**
     * 回到上一个前台应用（把当前任务移到后台，需要特权进程）。
     *
     * @deprecated Only pushes the current task back; nothing comes forward, so it looks like it
     * did nothing. Use the recorded previous package with [moveAppTaskToFrontBlocking] /
     * [startPackageBlocking] instead.
     */
    @Deprecated("Pushes the current task back instead of switching to a target app.")
    fun switchToPreviousApp(): Boolean {
        return if (isAppProcess) {
            false
        } else {
            runCatching {
                SystemServiceHelper.getSystemService(Context.ACTIVITY_SERVICE)
                    .execShellCmd("task", "move-to-back")
            }.isSuccess
        }
    }
}
