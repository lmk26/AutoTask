/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import android.content.Context
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import top.xjunz.tasker.api.ai.mcp.McpTypes.Risk
import kotlin.coroutines.resume

/**
 * The consent layer between the model and the device.
 *
 * Every tool call passes through here before it executes. The policy mirrors
 * how a terminal agent treats permissions - the model proposes, the human
 * disposes:
 *
 * - [Risk.SAFE] reads run silently (listing nodes, screen info).
 * - [Risk.NORMAL] actions (tap, swipe, launch) ask once per session per tool,
 *   with a "always allow this tool" escape hatch so it doesn't nag on every tap.
 * - [Risk.DANGEROUS] actions (force-stop, background cleanup, shell) ask
 *   *every single time* and cannot be remembered - these are the ones that
 *   lose data or reach privileged code.
 *
 * Denials are returned to the model as an error result so it can adapt
 * (ask for a fallback, or stop), instead of throwing.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpPermissionGate(private val context: Context) {

    /** Tools the user has blanket-approved for this session. */
    private val sessionApproved = mutableSetOf<String>()

    /** Remembers a denial so the model doesn't retry the same call in a loop. */
    private val deniedOnce = mutableSetOf<String>()

    /**
     * Returns true when [tool] may run. May show a dialog, which is why it
     * suspends. Must be called on the main thread to show UI.
     */
    suspend fun request(tool: McpTypes.Tool, args: JsonObject = JsonObject(emptyMap())): Boolean {
        // A destroyed sheet can't show a prompt; fail closed, never open.
        if (!isHostAlive()) return false

        return when (tool.risk) {
            Risk.SAFE -> true
            Risk.NORMAL -> {
                if (tool.name in sessionApproved) true else askNormal(tool, args)
            }
            Risk.DANGEROUS -> askDangerous(tool, args)
        }
    }

    /** Records that the user said no, so repeated identical calls are skipped. */
    fun noteDenied(tool: McpTypes.Tool) {
        deniedOnce += tool.name
    }

    fun wasDeniedBefore(tool: McpTypes.Tool): Boolean = tool.name in deniedOnce

    /**
     * Whether the host can still show a dialog.
     *
     * [context] may be a ContextThemeWrapper rather than the Activity itself,
     * so walk up instead of demanding the top-level type; refusing to run a
     * safe tool because the context is wrapped would be a false negative.
     */
    private fun isHostAlive(): Boolean {
        var ctx: Context? = context
        while (ctx != null) {
            if (ctx is android.app.Activity) {
                return !ctx.isDestroyed && !ctx.isFinishing
            }
            ctx = (ctx as? android.content.ContextWrapper)?.baseContext
        }
        return false
    }

    private suspend fun askNormal(tool: McpTypes.Tool, args: JsonObject): Boolean =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                MaterialAlertDialogBuilder(context)
                    .setTitle("AI 要执行操作")
                    .setMessage("「${tool.description}」\n\n允许 AI 使用这个能力吗？")
                    .setPositiveButton("允许本次") { _, _ ->
                        if (cont.isActive) cont.resume(true)
                    }
                    .setNeutralButton("本会话都允许") { _, _ ->
                        sessionApproved += tool.name
                        if (cont.isActive) cont.resume(true)
                    }
                    .setNegativeButton("拒绝") { _, _ ->
                        noteDenied(tool)
                        if (cont.isActive) cont.resume(false)
                    }
                    .setOnCancelListener {
                        if (cont.isActive) cont.resume(false)
                    }
                    .show()
            }
        }

    private suspend fun askDangerous(tool: McpTypes.Tool, args: JsonObject): Boolean =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                val builder = MaterialAlertDialogBuilder(context)
                    .setTitle("⚠️ 敏感操作，需要你确认")
                    .setMessage(buildDangerousMessage(tool, args))
                    .setPositiveButton("我知道风险，执行") { _, _ ->
                        if (cont.isActive) cont.resume(true)
                    }
                    .setNegativeButton("取消") { _, _ ->
                        noteDenied(tool)
                        if (cont.isActive) cont.resume(false)
                    }
                    .setOnCancelListener {
                        if (cont.isActive) cont.resume(false)
                    }
                val dialog = builder.show()
                // Make the destructive choice visually distinct.
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    ?.setTextColor(android.graphics.Color.parseColor("#B3261E"))
            }
        }

    /** Normal-tool prompt, also spelling out the concrete action when known. */
    private fun buildNormalMessage(tool: McpTypes.Tool, args: JsonObject): String {
        val detail = runCatching { tool.summarize(args) }.getOrNull()
        return buildString {
            appendLine(tool.description)
            if (!detail.isNullOrBlank()) {
                appendLine()
                appendLine("具体内容：${redact(detail)}")
            }
            appendLine()
            append("允许 AI 使用这个能力吗？")
        }
    }

    /**
     * The confirmation text. Shows *exactly* what will run - a user approving
     * a shell command has to see the command - with credentials redacted so the
     * dialog itself never becomes a leak.
     */
    private fun buildDangerousMessage(tool: McpTypes.Tool, args: JsonObject): String {
        val detail = runCatching { tool.summarize(args) }.getOrNull()
        return buildString {
            appendLine("AI 请求执行以下工具：")
            appendLine()
            appendLine(tool.name)
            if (!detail.isNullOrBlank()) {
                appendLine()
                appendLine("具体内容：")
                appendLine(redact(detail))
            }
            appendLine()
            appendLine(tool.description)
            appendLine()
            append("这个操作可能让应用丢失未保存的内容、或改动系统状态，且无法撤销。确认要让 AI 执行吗？")
        }
    }

    /** Masks things that look like credentials inside the command. */
    private fun redact(text: String): String = Secrets.redact(text)

    /** Forgets session approvals, e.g. when the AI request ends. */
    fun reset() {
        sessionApproved.clear()
        deniedOnce.clear()
    }
}
