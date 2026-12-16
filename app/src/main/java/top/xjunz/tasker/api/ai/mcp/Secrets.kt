/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

/**
 * Credential masking for anything we echo back to the user.
 *
 * Kept separate from the dialog so it can be unit-tested without a Context,
 * and so any future "show me what ran" surface reuses the same rules.
 *
 * @author chenyubo10665 2026/11/04
 */
object Secrets {

    private val BEARER = Regex("""(Bearer\s+)[A-Za-z0-9._+/=\-]{12,}""")

    private val KEYWORD = Regex(
        """((?:api[_\-]?key|token|secret|password)[=:\s]+)[^ \n]{8,}""",
        RegexOption.IGNORE_CASE
    )

    private val PROVIDER_KEY = Regex("""\b(sk|gho|ghp|xox[baprs])_[A-Za-z0-9_\-]{8,}""")

    fun redact(text: String): String = text
        .replace(BEARER, "${'$'}1<已隐藏>")
        .replace(KEYWORD, "${'$'}1<已隐藏>")
        .replace(PROVIDER_KEY, "<已隐藏>")
}
