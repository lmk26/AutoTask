/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

/**
 * One line of a task diff, tagged with how it relates to the original.
 */
data class DiffLine(val kind: Kind, val text: String) {
    enum class Kind { ADDED, REMOVED, UNCHANGED }
}

/**
 * Builds a readable diff between the task's current rules and the AI's
 * proposed rules, so the overview card can highlight what actually changed.
 *
 * Rules are compared by normalized text. Output order follows the *proposed*
 * list, so the user reads "what the task will look like", with removed
 * originals printed right before their replacements.
 *
 * @author chenyubo10665 2026/11/01
 */
object AiTaskDiff {

    private const val MAX_LINES = 60

    private fun normalize(s: String): String =
        s.trim().replace(Regex("\\s+"), " ")

    fun diff(before: List<String>, after: List<String>): List<DiffLine> {
        val b = before.map { normalize(it) }.filter { it.isNotEmpty() }
        val a = after.map { normalize(it) }.filter { it.isNotEmpty() }

        val beforeSet = b.toSet()
        val afterSet = a.toSet()
        val removed = b.filter { it !in afterSet }
        val added = a.filter { it !in beforeSet }

        // Nothing changed at all: show the rules as-is (unchanged markers).
        if (removed.isEmpty() && added.isEmpty()) {
            return a.take(MAX_LINES).map { DiffLine(DiffLine.Kind.UNCHANGED, it) }
        }

        val out = ArrayList<DiffLine>(removed.size + a.size)
        val paired = removed.size == added.size
        if (paired) {
            // Same number of changes on both sides: treat each index as a
            // replacement so the diff reads as "- old / + new" side by side.
            removed.forEachIndexed { i, old ->
                out += DiffLine(DiffLine.Kind.REMOVED, old)
                out += DiffLine(DiffLine.Kind.ADDED, added[i])
            }
        } else {
            removed.forEach { out += DiffLine(DiffLine.Kind.REMOVED, it) }
            added.forEach { out += DiffLine(DiffLine.Kind.ADDED, it) }
        }
        // Lines the AI kept are not shown as changes - the card already lists
        // the full rule set above, so the diff only highlights the deltas.
        return out.take(MAX_LINES)
    }

    /** Prefix used in the UI: `+` added, `−` removed, ` ` unchanged. */
    fun marker(kind: DiffLine.Kind): String = when (kind) {
        DiffLine.Kind.ADDED -> "+ "
        DiffLine.Kind.REMOVED -> "− "
        DiffLine.Kind.UNCHANGED -> "  "
    }
}
