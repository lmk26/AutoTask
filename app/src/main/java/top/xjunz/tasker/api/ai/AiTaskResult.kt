/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

/**
 * A generated / optimized task plan. This is a *human-readable* blueprint,
 * not a serialized object graph: the AI rewrites the task as plain structured
 * text (title, description, and an actionable rule list). Applying it writes
 * the title/description back (reliable) and surfaces the rule suggestions in
 * the editor for the user to apply with the existing rule picker - it never
 * mutates the runtime flow graph, so nothing can be corrupted.
 *
 * @author chenyubo10665 2026/11/01
 */
data class AiTaskPlan(
    val title: String,
    val description: String,
    val rules: List<String>,
    val summary: String,
    val rawText: String
)