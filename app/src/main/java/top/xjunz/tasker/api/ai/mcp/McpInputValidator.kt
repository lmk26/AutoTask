/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Validates tool arguments against the tool's own JSON Schema before anything
 * touches the device.
 *
 * Models are very good at emitting plausible-looking arguments - coordinates
 * outside the screen, a package name that does not exist, a shell command with
 * a pipe bomb in it. The schema alone can't express "within the current screen
 * bounds" or "actually an installed app", so those live here.
 *
 * Every rejection explains what was wrong, because the reason is fed back to
 * the model as the tool result and it usually corrects itself on the next turn.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpInputValidator(private val device: McpDeviceQueries) {

    /** Outcome of validation: either usable arguments or a rejection reason. */
    class Checked(val arguments: JsonObject, private val rejectionReason: String?) {
        val isFailure get() = rejectionReason != null
        fun rejection(): String = rejectionReason.orEmpty()
    }

    suspend fun validate(tool: McpTypes.Tool, raw: JsonObject): Checked {
        val schema = tool.inputSchema
        val properties = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        val required = (schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.content }
            .orEmpty()

        // ---- schema-level checks ----

        for (name in required) {
            val value = raw[name]
            val missing = value == null ||
                (value is JsonPrimitive && !value.isString && value.content.isBlank())
            if (missing) return reject("缺少必填参数 `$name`。")
        }

        for ((name, value) in raw) {
            val spec = properties[name] as? JsonObject
                ?: return reject("不允许的参数 `$name`（该工具不接受它）。")
            val prim = value as? JsonPrimitive
                ?: return reject("参数 `$name` 必须是单个值。")
            val expectedType = spec.stringOrNull("type")
            when (expectedType) {
                "integer" -> if (prim.content.toLongOrNull() == null) {
                    return reject("参数 `$name` 必须是整数，收到 ${prim.content}。")
                }
                "number" -> if (prim.content.toDoubleOrNull() == null) {
                    return reject("参数 `$name` 必须是数字，收到 ${prim.content}。")
                }
                "string" -> if (!prim.isString) {
                    return reject("参数 `$name` 必须是字符串。")
                }
            }
            val allowed = (spec["enum"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.content }
            if (!allowed.isNullOrEmpty() && prim.content !in allowed) {
                return reject("参数 `$name` 只能是 ${allowed.joinToString("/")}，收到 ${prim.content}。")
            }
            val number = prim.content.toDoubleOrNull()
            if (number != null) {
                spec.doubleOrNull("minimum")?.let { min ->
                    if (number < min) return reject("参数 `$name` 不能小于 ${min.toInt()}，收到 ${number.toInt()}。")
                }
                spec.doubleOrNull("maximum")?.let { max ->
                    if (number > max) return reject("参数 `$name` 不能大于 ${max.toInt()}，收到 ${number.toInt()}。")
                }
            }
        }

        // ---- semantic checks the schema can't express ----

        when (tool.name) {
            "tap", "long_press" -> {
                val size = device.screenSize()
                    ?: return reject("设备尺寸未知，无法校验坐标；请先调用 get_screen_info。")
                val x = raw.intOrNull("x")
                val y = raw.intOrNull("y")
                if (x == null || y == null) return reject("坐标必须是整数。")
                if (x < 0 || x >= size.width || y < 0 || y >= size.height) {
                    return reject(
                        "坐标 ($x, $y) 超出屏幕范围 ${size.width}x${size.height}，点击会落在屏幕外。"
                    )
                }
            }
            "swipe" -> {
                val size = device.screenSize()
                    ?: return reject("设备尺寸未知，无法校验坐标；请先调用 get_screen_info。")
                val x1 = raw.intOrNull("x1")
                val y1 = raw.intOrNull("y1")
                val x2 = raw.intOrNull("x2")
                val y2 = raw.intOrNull("y2")
                if (x1 == null || y1 == null || x2 == null || y2 == null) {
                    return reject("滑动坐标必须都是整数。")
                }
                if (listOf(x1, x2).any { it < 0 || it >= size.width } ||
                    listOf(y1, y2).any { it < 0 || it >= size.height }
                ) {
                    return reject("滑动坐标超出屏幕范围 ${size.width}x${size.height}。")
                }
                if (x1 == x2 && y1 == y2) {
                    return reject("起止点相同，这次滑动没有任何效果。")
                }
            }
            "input_text" -> {
                val text = raw.stringOrNull("text").orEmpty()
                if (text.length > MAX_TEXT) {
                    return reject("文本过长（${text.length} 字符，上限 $MAX_TEXT）。")
                }
                if (text.any { it.code < 0x20 && it != '\n' }) {
                    return reject("文本包含控制字符，无法安全输入。")
                }
            }
            "launch_app", "force_stop_app" -> {
                val pkg = raw.stringOrNull("package").orEmpty()
                if (!isPackageNameSafe(pkg)) return reject("包名格式非法：`$pkg`。")
                if (device.isPackageInstalled(pkg) == false) {
                    return reject("未安装该应用：`$pkg`。")
                }
            }
            "run_shell" -> {
                val cmd = raw.stringOrNull("command").orEmpty()
                if (cmd.isBlank()) return reject("命令为空。")
                if (cmd.length > MAX_COMMAND) {
                    return reject("命令过长（${cmd.length} 字符，上限 $MAX_COMMAND）。")
                }
                // Not a security boundary (the tool runs with our own
                // privileges), but refusing catastrophic commands keeps a bad
                // completion from bricking the user's device.
                val forbidden = FORBIDDEN_SHELL.firstOrNull { it.containsMatchIn(cmd) }
                if (forbidden != null) {
                    return reject("该命令包含破坏性操作，已拒绝执行：`${cmd.take(80)}`。")
                }
            }
            "kill_background_apps" -> {
                val white = raw.stringOrNull("whitelist").orEmpty()
                val bad = white.split(',', '，')
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !isPackageNameSafe(it) }
                if (bad != null) return reject("白名单里有非法包名：`$bad`。")
            }
        }

        return Checked(raw, null)
    }

    private fun reject(reason: String) = Checked(JsonObject(emptyMap()), reason)

    companion object {
        private const val MAX_TEXT = 2000
        private const val MAX_COMMAND = 500

        /** Package names are boring on purpose; anything else is a mistake. */
        private val PACKAGE_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        /**
         * Commands that can wipe data or hang the device. Blocked outright:
         * there is no legitimate automation need for them, and a model typing
         * "rm -rf /" must not be able to.
         */
        private val FORBIDDEN_SHELL = listOf(
            Regex("(?i)\\brm\\s+-rf?\\s+/"),
            Regex("(?i)\\bmkfs\\b"),
            Regex("(?i)\\bdd\\s+if="),
            Regex("(?i)\\bwipe\\s+(data|userdata)"),
            Regex("(?i)\\bpm\\s+clear\\s+android"),
            Regex(":\\(\\)\\s*\\{"),
            Regex("(?i)\\bchmod\\s+-R\\s+777\\s+/")
        )

        fun isPackageNameSafe(pkg: String): Boolean =
            pkg.length in 3..200 && PACKAGE_PATTERN.matches(pkg)
    }
}

/** What validation needs to know about the device. */
interface McpDeviceQueries {
    suspend fun screenSize(): ScreenSize?
    suspend fun isPackageInstalled(pkg: String): Boolean?
}

data class ScreenSize(val width: Int, val height: Int)
