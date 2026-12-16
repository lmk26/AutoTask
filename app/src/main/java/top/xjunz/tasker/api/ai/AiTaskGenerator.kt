/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Builds the prompt and parses the AI's reply into an [AiTaskPlan].
 *
 * The model is asked to output a **strict JSON** of the form
 * `{"title": "...", "description": "...", "rules": ["..."], "summary": "..."}`.
 * Parsing is tolerant; a reply that yields no usable title/rules is rejected
 * so the caller reports a clear format error and nothing is overwritten.
 *
 * @author chenyubo10665 2026/11/01
 */
object AiTaskGenerator {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun systemPrompt(toolsEnabled: Boolean = false): String {
        val base = """
你是 AutoTask 手机自动化的资深专家。你会收到一个任务的当前规则（可读形式）以及（可能有的）最近运行记录，也可能收到用户的额外需求。

请基于这些信息，产出一个**优化后或按需求重构后的任务方案**，格式为严格 JSON：

{
  "title": "任务标题（保留原标题或合理改进）",
  "description": "任务描述（可空，用一段话说明这个任务做什么）",
  "rules": [
    "规则一的可读描述，例如：当屏幕亮起时 / 如果应用是微信 / 那么执行：返回上一页",
    "规则二…"
  ],
  "summary": "一句话概括本次改动要点（用于变更概览）"
}

要求：
- 只输出这一个 JSON 对象，不要 markdown 代码块包装，不要任何多余文字。
- rules 用简洁、可执行的可读语言描述触发条件、判断条件和执行动作。
- 若原始任务没有问题，可以保持大体不变，仅在 summary 说明"无实质改动，仅整理"。
- 不要虚构不存在的系统能力；基于你所看到的规则类型合理优化。
""".trimIndent()
        if (!toolsEnabled) return base
        return base + "\n\n" + """
# 你可以操作这台手机

除了产出方案，你还可以调用工具**真实操作手机**来核实情况（例如确认界面上到底有没有某个按钮、
某个应用现在是否在前台）。可用能力包括：读取屏幕与界面控件、点击、长按、滑动、输入文字、
返回/主页/最近任务、启动应用、强制停止应用、清理后台、执行 shell 命令。

使用规则：
- 需要操作设备时直接调用工具，不要臆测坐标；先调用 `get_screen_info` 或
  `list_ui_nodes` 拿到真实坐标再点。
- **每一次调用都会经过用户授权**；敏感操作（强制停止、清理后台、shell）每次都会弹二次确认。
  如果用户拒绝，不要反复重试同一个操作，换思路或直接产出方案并说明需要手动完成。
- 参数必须落在合法范围：坐标要在屏幕内，包名要真实存在。被拒绝时读错误信息并修正。
- 探明情况后，仍然要按上面的 JSON 格式产出方案。只有在确实需要时才操作设备。
""".trimIndent()
    }

    fun userPrompt(
        title: String,
        taskRules: String,
        records: String,
        userRequest: String
    ): String {
        return buildString {
            appendLine("# 当前任务")
            appendLine("标题: $title")
            appendLine()
            appendLine(taskRules)
            if (records.isNotBlank() && records.contains("运行记录")) {
                appendLine()
                appendLine(records)
            }
            val req = userRequest.trim()
            if (req.isNotEmpty()) {
                appendLine()
                appendLine("# 用户需求")
                appendLine(req)
            }
            appendLine()
            append("请输出优化后的任务方案 JSON。")
        }.let { AiTaskContext.truncateForPrompt(it) }
    }

    /**
     * Parses the AI reply into an [AiTaskPlan]. Returns null if the reply
     * contains no usable JSON with a title and at least a rules array.
     */
    fun parse(raw: String): AiTaskPlan? {
        val cleaned = extractJson(raw) ?: return null
        val obj = runCatching { json.parseToJsonElement(cleaned).jsonObject }.getOrNull()
            ?: return null
        val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
        val description = obj["description"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rules = obj["rules"]?.jsonArray?.mapNotNull {
            it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s: String -> s.isNotEmpty() }
        } ?: emptyList()
        val summary = obj["summary"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isNullOrEmpty() && rules.isEmpty()) return null
        return AiTaskPlan(
            title = title ?: "",
            description = description,
            rules = rules,
            summary = summary,
            rawText = raw
        )
    }

    private fun extractJson(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        val noFence = s.removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        if (noFence.startsWith("{")) {
            val first = noFence.indexOf('{')
            val last = noFence.lastIndexOf('}')
            if (first >= 0 && last > first) return noFence.substring(first, last + 1)
        }
        return null
    }
}
