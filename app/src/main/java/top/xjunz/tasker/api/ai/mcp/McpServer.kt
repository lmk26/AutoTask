/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import top.xjunz.tasker.api.ai.mcp.McpTypes.CallResult
import top.xjunz.tasker.api.ai.mcp.McpTypes.ContentBlock

/**
 * An in-process MCP server.
 *
 * The protocol is spoken directly in memory: an AI request hands us a
 * JSON-RPC message and gets one back, so there is no socket, no subprocess and
 * no Binder traffic. That is the whole point - automation abilities are already
 * plain Kotlin calls inside this process, and wrapping them in a transport
 * would add failure modes (and a battery cost) for no benefit.
 *
 * The server is created per AI request and shut down with it ([close]), so
 * tools only exist while a generation is actually running.
 *
 * Spec surface implemented: initialize, notifications/initialized,
 * tools/list, tools/call, ping. Anything else returns JSON-RPC -32601.
 *
 * @author chenyubo10665 2026/11/03
 */
class McpServer(
    private val registry: McpToolRegistry,
    private val validator: McpInputValidator
) {

    private var initialized = false

    private var closed = false

    /**
     * Handles one JSON-RPC message and returns one JSON-RPC response.
     * Notifications (messages without an id) get a null response, per spec.
     */
    suspend fun handle(raw: String): String? {
        if (closed) return null
        val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return errorResponse(null, PARSE_ERROR, "malformed JSON-RPC message").toString()
        val id = root["id"]
        val method = root["method"]?.jsonPrimitive?.content
        if (method == null) {
            return errorResponse(id, INVALID_REQUEST, "missing method").toString()
        }
        val params = root["params"] as? JsonObject ?: JsonObject(emptyMap())

        // A notification has no id; still act on it but return nothing.
        val isNotification = id == null
        val response: JsonObject = when (method) {
            "initialize" -> {
                initialized = true
                result(id, initializeResult())
            }
            "notifications/initialized" -> return null
            "ping" -> result(id, buildJsonObject {})
            "tools/list" -> {
                if (!initialized) {
                    return errorResponse(id, INVALID_REQUEST, "not initialized").toString()
                }
                result(id, buildJsonObject {
                    put("tools", buildJsonArray {
                        registry.descriptors().forEach { add(it.toJson()) }
                    })
                })
            }
            "tools/call" -> callTool(id, params)
            else -> errorResponse(id, METHOD_NOT_FOUND, "unknown method: $method")
        }
        return if (isNotification) null else response.toString()
    }

    private suspend fun callTool(id: JsonElement?, params: JsonObject): JsonObject {
        if (!initialized) return errorResponse(id, INVALID_REQUEST, "not initialized")
        val name = params["name"]?.jsonPrimitive?.content
            ?: return errorResponse(id, INVALID_PARAMS, "missing tool name")
        val tool = registry.find(name)
            ?: return errorResponse(id, INVALID_PARAMS, "unknown tool: $name")
        val args = (params["arguments"] as? JsonObject) ?: JsonObject(emptyMap())

        // Reject bad arguments before any device action runs. The model can
        // hallucinate coordinates or package names, so this is the guard rail
        // that keeps a bad completion from turning into a real tap.
        val checked = validator.validate(tool, args)
        if (checked.isFailure) {
            return result(id, CallResult(
                content = listOf<ContentBlock>(ContentBlock.Text(checked.rejection())),
                isError = true
            ).toJson())
        }
        return try {
            val output = registry.invoke(tool, checked.arguments)
            result(id, CallResult(
                content = listOf<ContentBlock>(ContentBlock.Text(output)),
                isError = false
            ).toJson())
        } catch (t: Throwable) {
            // A tool that blew up is a tool result, not a protocol error: the
            // model should see the failure and decide what to do next.
            result(id, CallResult(
                content = listOf<ContentBlock>(ContentBlock.Text(
                    "工具执行失败：${t.message ?: t.javaClass.simpleName}"
                )),
                isError = true
            ).toJson())
        }
    }

    private fun initializeResult(): JsonObject = buildJsonObject {
        put("protocolVersion", PROTOCOL_VERSION)
        put("capabilities", buildJsonObject {
            put("tools", buildJsonObject { })
        })
        put("serverInfo", buildJsonObject {
            put("name", SERVER_NAME)
            put("version", SERVER_VERSION)
        })
    }

    private fun result(id: JsonElement?, payload: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonPrimitive(""))
        put("result", payload)
    }

    private fun errorResponse(id: JsonElement?, code: Int, message: String): JsonObject =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonPrimitive(""))
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }

    /** Stops serving: any message after this is dropped. */
    fun close() {
        closed = true
        registry.close()
    }

    val isClosed get() = closed

    companion object {
        const val PROTOCOL_VERSION = "2024-11-05"
        const val SERVER_NAME = "autotask-automation"
        const val SERVER_VERSION = "1.0.0"

        private const val PARSE_ERROR = -32700
        private const val INVALID_REQUEST = -32600
        private const val METHOD_NOT_FOUND = -32601
        private const val INVALID_PARAMS = -32602

        internal val json = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}
