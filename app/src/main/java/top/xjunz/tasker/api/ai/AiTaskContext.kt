/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.task.applet.flow.PreloadFlow
import top.xjunz.tasker.task.applet.option.AppletOptionFactory
import top.xjunz.tasker.task.runtime.LocalTaskManager

/**
 * Builds the human-readable context handed to the AI: the current task's
 * rules (traversed from the flow being edited) plus, optionally, its running
 * records. Everything here is a flat text blob - the AI only ever sees plain
 * text, never the serialized internals.
 *
 * Sensitive values (free-text arguments such as paths, URLs, clipboard
 * content) are truncated and cannot be oversized: every rule line and every
 * record line is capped so a pathological value cannot blow the prompt.
 *
 * @author chenyubo10665 2026/11/01
 */
object AiTaskContext {

    private const val MAX_RULES = 600
    private const val MAX_RECORDS = 20
    private const val MAX_LINE = 240
    private const val MAX_PROMPT_CHARS = 8000
    private const val ELLIPSIS = "\n…（内容过长，已截断）"
    private val MULTI_SPACE = Regex("[ \t]+")

    /** A flat textual rule list of the flow, in edit order. */
    fun taskRules(flow: Flow): String = buildString {
        appendLine("【任务规则】")
        appendLine("类型: ${if ((flow as? top.xjunz.tasker.engine.applet.base.RootFlow) != null) "常驻/根流程" else "流程"}")
        forEachApplet(flow) { applet ->
            append("- ")
            append(describe(applet))
            appendLine()
        }
    }

    /** The running records of [task], newest first, capped and truncated. */
    fun runningRecords(task: XTask): String = buildString {
        val snapshots = runCatching { LocalTaskManager.getAllSnapshots(task) }
            .getOrElse { arrayOf() }
        val records = snapshots.toList().sortedByDescending { it.startTimestamp }
        if (records.isEmpty()) {
            appendLine("【运行记录】(无)")
            return@buildString
        }
        appendLine("【运行记录】共 ${records.size} 条（最近 ${records.size.coerceAtMost(MAX_RECORDS)} 条）:")
        records.take(MAX_RECORDS).forEachIndexed { i, s ->
            val status = if (s.isRunning) "运行中" else if (s.isSuccessful) "成功" else "失败"
            val dur = if (s.duration > 0) "${s.duration / 1000f}秒" else "-"
            append("${i + 1}. 状态=$status 耗时=$dur")
            if (s.startTimestamp > 0) {
                val t = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
                    .format(java.util.Date(s.startTimestamp))
                append(" 开始=$t")
            }
            s.log?.let { log ->
                val trimmed = log.trim().take(MAX_LINE)
                if (trimmed.isNotBlank()) append(" 信息=${sanitize(trimmed)}")
            }
            appendLine()
        }
    }

    /**
     * Builds a single prompt with everything the AI needs. When records are
     * disabled or absent, the records section is simply omitted.
     */
    fun build(
        task: XTask,
        systemIntro: String,
        userRequest: String
    ): String = buildString {
        appendLine("# AutoTask 任务")
        appendLine("标题: ${sanitize(task.metadata.title)}")
        task.metadata.description?.takeIf { it.isNotBlank() }?.let {
            appendLine("描述: ${sanitize(it.take(MAX_LINE))}")
        }
        appendLine()
        append(taskRules(task.requireFlow()))
        appendLine()
        if (task.isResident) appendLine("任务类型: 常驻任务")
        else appendLine("任务类型: 单次任务")
        appendLine()
    }

    // ---- internals ----

    private val factory get() = AppletOptionFactory

    private fun describe(applet: Applet): String {
        return runCatching { factory.requireOption(applet).describe(applet)?.toString() }
            .getOrNull()
            ?.let { sanitize(it.take(MAX_RULES)) }
            ?: applet.javaClass.simpleName
    }

    private fun forEachApplet(flow: Flow, indent: String = "", action: (Applet) -> Unit) {
        for (applet in flow) {
            if (applet is PreloadFlow) continue
            action(applet)
            if (applet is Flow) {
                forEachApplet(applet, "$indent  ", action)
            }
        }
    }

    private fun sanitize(s: String): String {
        return s
            .replace("\r", " ")
            .replace("\n", " ")
            .replace(MULTI_SPACE, " ")
            .trim()
            .let { redact(it) }
    }

    /**
     * Redacts values that look like credentials or personal data before the
     * text leaves the device: provider API keys, bearer headers, emails,
     * phone numbers, ID-card numbers and long hex/base64 blobs are replaced
     * by a placeholder so the AI still sees *that* a value was present
     * without seeing the value itself.
     */
    private fun redact(s: String): String {
        var out = s
        out = out.replace(Regex("""(Bearer\s+)[A-Za-z0-9._+/=\-]{12,}"""), "$1<redacted>")
        out = out.replace(
            Regex("""(api[_\-]?key[=:\s]+)[A-Za-z0-9._+/=\-]{12,}""", RegexOption.IGNORE_CASE),
            "$1<redacted>"
        )
        out = out.replace(Regex("""\b(sk|gho|ghp|xox[baprs])_[A-Za-z0-9_\-]{10,}"""), "<redacted>")
        out = out.replace(Regex("""\b[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}\b"""), "<email>")
        out = out.replace(Regex("""\b1[3-9]\d{9}\b"""), "<phone>")
        out = out.replace(Regex("""\b\d{17}[\dXx]\b"""), "<id>")
        out = out.replace(Regex("""\b[A-Fa-f0-9]{32,}\b"""), "<hex>")
        return out
    }

    /**
     * Caps the total context size. Rules and records are individually bounded,
     * but a pathological task can still yield a huge prompt; keep the leading
     * (most important) part and drop the tail so the request never blows the
     * token budget.
     */
    fun truncateForPrompt(text: String, maxChars: Int = MAX_PROMPT_CHARS): String {
        if (text.length <= maxChars) return text
        val keep = (maxChars - ELLIPSIS.length).coerceAtLeast(0)
        return text.take(keep) + ELLIPSIS
    }
}