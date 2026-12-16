/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.util.flatSize

/**
 * Static "test" of selected rules, backing the *测试规则* batch action.
 *
 * The editor is not a runtime: really executing the selection would fire real actions (shell
 * commands, clicks, ...) against whatever happens to be on screen, which is never what a user means
 * by "test these rules" inside the editor. Instead this performs the same static checks the save
 * button performs, per selected rule, and additionally reports dangling references, so the answer is
 * "these rules are well-formed / here is what is wrong" without side effects.
 *
 * This object has no Android dependency; it is exercised by the JVM production suite.
 *
 * @author chenyubo10665 2026/11/20
 */
object AppletRuleInspector {

    /** One problem found in a selection. */
    class Issue(
        /** The rule the problem belongs to (the selection root, not a nested child). */
        val owner: Applet,
        /** `StaticError` code, or [NO_STATIC_ERROR] for an inspector-only finding. */
        val code: Int,
        /** `StaticError` argument, e.g. the dangling reference name. */
        val arg: String? = null,
    )

    /** Marks findings that do not correspond to a `StaticError` code. */
    const val NO_STATIC_ERROR = -1

    /** Marks a reference name that no earlier rule in the same task provides. */
    const val CODE_DANGLING_REFERENCE = -2

    class Report(
        val checked: Int,
        val totalRules: Int,
        val issues: List<Issue>,
    ) {
        val isHealthy: Boolean get() = issues.isEmpty()
    }

    /**
     * Inspect [selection]. [root] is the task's root flow and is used to resolve reference names
     * in document order, so a rule referring to an earlier rule is *not* reported.
     */
    fun inspect(selection: List<Applet>, root: Flow): Report {
        if (selection.isEmpty()) return Report(0, 0, emptyList())
        val issues = ArrayList<Issue>()
        val total = selection.sumOf { it.flatSize }
        selection.forEach { applet ->
            // Static checks are defined for flows; an action/criterion has no children to check.
            if (applet is Flow) {
                runCatching { applet.performStaticCheck() }.getOrNull()?.let { error ->
                    issues.add(Issue(applet, error.code, error.arg))
                }
            }
            // A rule may only consume referents produced earlier in document order, exactly as
            // RootFlow.checkInvalidReference validates on save.
            AppletClipboardPaster.collectUnresolvedReferences(root, listOf(applet))
                .forEach { name ->
                    issues.add(Issue(applet, CODE_DANGLING_REFERENCE, name))
                }
        }
        return Report(selection.size, total, issues)
    }
}
