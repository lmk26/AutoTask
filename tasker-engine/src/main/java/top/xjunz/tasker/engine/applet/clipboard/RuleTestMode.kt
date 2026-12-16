/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.engine.applet.clipboard

/**
 * How the editor's *测试规则* (test rules) action behaves.
 *
 * The closed-source original really runs the selected rules, so that is the default here as well:
 * [EXECUTE] performs a real (but tightly bounded) run of only the selected rules. [STATIC] keeps
 * the previous side-effect-free behaviour, i.e. [AppletRuleInspector] plus the issue dialog.
 *
 * Stored as an Int because `Preferences` only supports primitives; read through [fromValue], which
 * falls back to [EXECUTE] for any unknown value (matching the closed-source default instead of
 * silently downgrading a user's setting).
 *
 * @see RuleClipboardMode
 * @author chenyubo10665 2026/11/21
 */
enum class RuleTestMode(val value: Int) {

    /** Default. Really execute the selected rules through the engine. */
    EXECUTE(0),

    /** Only check the selection, never touch the screen. */
    STATIC(1);

    companion object {
        fun fromValue(value: Int): RuleTestMode =
            entries.firstOrNull { it.value == value } ?: EXECUTE
    }
}
