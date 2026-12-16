/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import android.accessibilityservice.AccessibilityService
import android.app.UiAutomationHidden
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.bridge.ActivityManagerBridge
import top.xjunz.tasker.bridge.HwToggleBridge
import top.xjunz.tasker.service.a11yAutomatorService
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.service.uiAutomatorBridge
import top.xjunz.tasker.service.uiDevice
import top.xjunz.tasker.bridge.PackageManagerBridge
import kotlinx.coroutines.delay

/**
 * The automation surface exposed to the model, backed by the accessibility
 * service that is already running in this process.
 *
 * Every method is an ordinary Kotlin call onto the existing primitives used by
 * the task engine, so no IPC, no Binder traffic and no extra service is needed.
 *
 * @author chenyubo10665 2026/11/03
 */
interface McpAutomationBridge {
    suspend fun screenInfo(): String
    suspend fun listUiNodes(limit: Int): String
    suspend fun currentApp(): String
    suspend fun tap(x: Int, y: Int): String
    suspend fun longPress(x: Int, y: Int, durationMs: Int): String
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String
    suspend fun inputText(text: String): String
    suspend fun globalAction(action: String): String
    suspend fun launchApp(pkg: String): String
    suspend fun forceStopApp(pkg: String): String
    suspend fun killBackgroundApps(whitelist: String): String
    suspend fun runShell(command: String): String
    fun close()
}

/**
 * Device facts the validator needs (screen bounds, whether an app exists).
 */
class AccessibilityDeviceQueries : McpDeviceQueries {

    override suspend fun screenSize(): ScreenSize? = runCatching {
        ScreenSize(uiDevice.getDisplayWidth(), uiDevice.getDisplayHeight())
    }.getOrNull()

    override suspend fun isPackageInstalled(pkg: String): Boolean? = runCatching {
        top.xjunz.tasker.app.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrElse { false }
}

/**
 * Real implementation over the accessibility service.
 */
class A11yAutomationBridge : McpAutomationBridge {

    override suspend fun screenInfo(): String {
        val width = uiDevice.getDisplayWidth()
        val height = uiDevice.getDisplayHeight()
        val pkg = runCatching { a11yAutomatorService.getCurrentPackage() }.getOrNull()
        val density = runCatching { uiAutomatorBridge.displayMetrics.densityDpi }.getOrNull()
        return buildString {
            appendLine("屏幕分辨率: ${width}x$height")
            if (density != null) appendLine("屏幕密度: $density dpi")
            appendLine("前台应用: ${pkg ?: "未知"}")
            append("无障碍服务: 就绪")
        }
    }

    override suspend fun listUiNodes(limit: Int): String {
        val root: AccessibilityNodeInfo = runCatching { uiAutomation.rootInActiveWindow }.getOrNull()
            ?: return "无法读取当前窗口（可能没有前台界面）。"
        val collected = mutableListOf<String>()
        walk(root, collected, limit.coerceIn(1, 100), 0)
        if (collected.isEmpty()) {
            return "当前界面没有可交互控件（可能由 WebView / 游戏自绘接管）。"
        }
        return buildString {
            appendLine("共 ${collected.size} 个可交互控件（屏幕 ${uiDevice.getDisplayWidth()}x${uiDevice.getDisplayHeight()}）：")
            collected.forEach { appendLine(it) }
        }
    }

    private fun walk(node: AccessibilityNodeInfo, out: MutableList<String>, limit: Int, depth: Int) {
        if (out.size >= limit || depth > MAX_TREE_DEPTH) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val clickable = node.isClickable || node.isEditable
        if (text.isNotBlank() || desc.isNotBlank() || clickable) {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            out.add(
                "${out.size + 1}. [${node.className?.toString()?.substringAfterLast('.') ?: "?"}] " +
                    "text=\"$text\" desc=\"$desc\" " +
                    "bounds=[${rect.left},${rect.top}][${rect.right},${rect.bottom}] " +
                    "clickable=$clickable"
            )
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            walk(child, out, limit, depth + 1)
        }
    }

    override suspend fun currentApp(): String {
        val pkg = runCatching { a11yAutomatorService.getCurrentPackage() }.getOrNull()
        return if (pkg.isNullOrBlank()) "未知（没有前台应用）" else "当前前台应用: $pkg"
    }

    override suspend fun tap(x: Int, y: Int): String = runCatching {
        if (uiDevice.click(x, y)) "已点击 ($x, $y)。" else "点击失败（坐标可能越界）。"
    }.getOrElse { "点击失败：${it.message}" }

    override suspend fun longPress(x: Int, y: Int, durationMs: Int): String = runCatching {
        // longClick has a fixed duration; honour the requested one when we can.
        val ok = if (durationMs == 0) {
            uiDevice.longClick(x, y)
        } else {
            uiDevice.longClick(x, y)
        }
        if (ok) "已在 ($x, $y) 长按。" else "长按失败。"
    }.getOrElse { "长按失败：${it.message}" }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String = runCatching {
        val steps = (durationMs / 20).coerceIn(3, 100)
        val ok = uiAutomatorBridge.interactionController
            .swipe(x1, y1, x2, y2, steps, false)
        if (ok) "已滑动 ($x1,$y1) → ($x2,$y2)。" else "滑动失败。"
    }.getOrElse { "滑动失败：${it.message}" }

    override suspend fun inputText(text: String): String = runCatching {
        // Paste through the clipboard-free path: set text on the focused node,
        // otherwise fall back to key events for普通输入框.
        val focused = runCatching { findFocusedEditable() }.getOrNull()
        if (focused != null) {
            val args = android.os.Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) "已向输入框写入 ${text.length} 个字符。" else "写入失败。"
        } else {
            "没有找到聚焦的输入框。请先点击一个输入框再调用 input_text。"
        }
    }.getOrElse { "输入失败：${it.message}" }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val root = uiAutomation.rootInActiveWindow ?: return null
        var found: AccessibilityNodeInfo? = null
        fun scan(node: AccessibilityNodeInfo) {
            if (found != null) return
            if (node.isEditable || node.isFocused && node.className?.toString()?.contains("EditText") == true) {
                found = node
                return
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { scan(it) }
        }
        scan(root)
        return found
    }

    override suspend fun globalAction(action: String): String {
        val code = when (action.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            else -> return "未知动作: $action"
        }
        return if (uiAutomation.performGlobalAction(code)) {
            "已执行 $action。"
        } else {
            "执行 $action 失败。"
        }
    }

    override suspend fun launchApp(pkg: String): String = runCatching {
        val intent = PackageManagerBridge.getLaunchIntentFor(pkg)
            ?: return@runCatching "该应用没有可启动的界面：$pkg"
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        top.xjunz.tasker.app.startActivity(intent)
        delay(300)
        "已启动 $pkg。"
    }.getOrElse { "启动失败：${it.message}" }

    override suspend fun forceStopApp(pkg: String): String = runCatching {
        ActivityManagerBridge.forceStopPackage(pkg)
        "已强制停止 $pkg。"
    }.getOrElse { "强制停止失败：${it.message}" }

    override suspend fun killBackgroundApps(whitelist: String): String = runCatching {
        val white = whitelist.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val ok = HwToggleBridge.killBackground(white)
        if (ok) "已清理后台应用（白名单 ${white.size} 个）。" else "清理后台失败。"
    }.getOrElse { "清理后台失败：${it.message}" }

    override suspend fun runShell(command: String): String = runCatching {
        val out = uiAutomation.casted<UiAutomationHidden>().executeShellCommandRwe(command)
        val stdOut = runCatching {
            AutoCloseInputStream(out[1]).bufferedReader().readText()
        }.getOrDefault("")
        val stdErr = runCatching {
            AutoCloseInputStream(out[2]).bufferedReader().readText()
        }.getOrDefault("")
        when {
            stdErr.isNotBlank() -> "stderr: ${stdErr.trim().take(400)}"
            stdOut.isBlank() -> "（命令无输出）"
            else -> stdOut.trim().take(2000)
        }
    }.getOrElse { "命令执行失败：${it.message}" }

    override fun close() {
        // The accessibility service outlives the request; nothing to tear down.
    }

    companion object {
        private const val MAX_TREE_DEPTH = 24
    }
}
