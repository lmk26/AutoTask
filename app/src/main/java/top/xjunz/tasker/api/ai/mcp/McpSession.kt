/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray

/**
 * One AI request's view of the automation tools.
 *
 * Created when a generation starts and [close]d when it ends, so the tool
 * surface - and the permission grants it collected - die with the request
 * instead of lingering for the lifetime of the app.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpSession(private val context: Context) {

    private val bridge: McpAutomationBridge = A11yAutomationBridge()

    private val permissions = McpPermissionGate(context)

    private val validator = McpInputValidator(AccessibilityDeviceQueries())

    private val registry = McpToolRegistry(bridge)

    private val server = McpServer(registry, validator)

    private var closed = false

    /** MCP handshake, done once when the session opens. */
    suspend fun initialize(): String? = server.handle(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", JsonPrimitive(1))
            put("method", "initialize")
            put("params", buildJsonObject {
                put("protocolVersion", McpServer.PROTOCOL_VERSION)
                put("clientInfo", buildJsonObject {
                    put("name", "autotask")
                    put("version", McpServer.SERVER_VERSION)
                })
            })
        }.toString()
    )

    /** Tools advertised to the model, as an OpenAI-style `tools` array. */
    suspend fun openAiTools(): String {
        val listResp = server.handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", JsonPrimitive(2))
                put("method", "tools/list")
                put("params", buildJsonObject {})
            }.toString()
        ) ?: return "[]"
        val root = runCatching { McpServer.json.parseToJsonElement(listResp) }.getOrNull()
            ?: return "[]"
        val tools = root.jsonObjectOrNull()?.get("result")?.jsonObjectOrNull()?.get("tools")
            ?: return "[]"
        return buildJsonArray {
            (tools as? kotlinx.serialization.json.JsonArray)?.forEach { element ->
                val tool = element.jsonObjectOrNull() ?: return@forEach
                add(buildJsonObject {
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", tool["name"] ?: JsonPrimitive(""))
                        put("description", tool["description"] ?: JsonPrimitive(""))
                        put("parameters", tool["inputSchema"] ?: buildJsonObject {})
                    })
                })
            }
        }.toString()
    }

    /**
     * Executes one tool call requested by the model.
     *
     * Returns the tool result text to feed back into the conversation, or a
     * denial message if the user refused. Never throws: a failure here should
     * become a tool result the model can react to.
     */
    suspend fun callTool(name: String, argumentsJson: String): String {
        // Log the tool and the argument *shape* only: parameters may carry
        // user text, which should not land in logcat.
        android.util.Log.d("McpSession", "callTool name=$name argsLen=${argumentsJson.length}")
        if (closed) return "会话已结束，工具不可用。"
        val tool = registry.find(name)
            ?: return "未知工具：$name"
        val args = runCatching {
            McpServer.json.parseToJsonElement(argumentsJson).jsonObjectOrNull()
        }.getOrNull() ?: JsonObject(emptyMap())

        // 1. Consent. Sensitive operations always re-confirm; normal ones ask
        //    once per session; reads pass straight through.
        if (!permissions.request(tool, args)) {
            android.util.Log.d("McpSession", "permission denied for ${tool.name}")
            return "用户拒绝了这次 ${tool.name} 调用（或取消了确认）。不要重复尝试同一个操作，" +
                "可以换一种方式，或者直接结束并说明需要用户手动完成。"
        }

        // 2. Validation, after consent: the user approved the *intent*, the
        //    parameters still have to be sane before we touch the device.
        val checked = validator.validate(tool, args)
        if (checked.isFailure) {
            return "参数校验未通过，未执行：${checked.rejection()}"
        }

        // 3. Execute through the MCP server so the result shape matches the
        //    protocol exactly (content blocks + isError).
        val response = server.handle(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", JsonPrimitive(3))
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", name)
                    put("arguments", checked.arguments)
                })
            }.toString()
        ) ?: return "工具无响应。"
        return extractResultText(response)
    }

    private fun extractResultText(response: String): String {
        val root = runCatching { McpServer.json.parseToJsonElement(response) }.getOrNull()
        val result = root?.jsonObjectOrNull()?.get("result")?.jsonObjectOrNull()
            ?: return "工具返回了无法解析的响应。"
        val content = result["content"] as? kotlinx.serialization.json.JsonArray
        val text = content?.mapNotNull {
            it.jsonObjectOrNull()?.get("text")?.let { t ->
                (t as? JsonPrimitive)?.content
            }
        }?.joinToString("\n").orEmpty()
        val isError = (result["isError"] as? JsonPrimitive)?.content?.toBoolean() ?: false
        return text.ifBlank { if (isError) "工具执行失败。" else "（无输出）" }
    }

    /**
     * True when the automation service can actually be used.
     *
     * The live instance lives in this process but may still be null right after
     * the app starts (or after the service was re-bound), so fall back to the
     * system's own record of which accessibility services are enabled. Saying
     * "not available" to a user who *has* enabled it would be worse than
     * letting the first tool call fail with a real error.
     */
    fun isAutomationAvailable(): Boolean {
        if (runCatching { top.xjunz.tasker.service.A11yAutomatorService.get() }.getOrNull() != null) {
            return true
        }
        return runCatching {
            val enabled = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            enabled.split(':').any { it.contains(context.packageName) }
        }.getOrDefault(false)
    }

    fun close() {
        if (closed) return
        closed = true
        permissions.reset()
        server.close()
    }

    private fun kotlinx.serialization.json.JsonElement.jsonObjectOrNull(): JsonObject? =
        this as? JsonObject
}