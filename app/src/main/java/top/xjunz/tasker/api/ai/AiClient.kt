/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * OpenAI-compatible chat/models client. Speaks plain `/v1/chat/completions`
 * and `/v1/models`, so it works with OpenAI, DeepSeek, Moonshot, Ollama and
 * other OpenAI-format providers.
 *
 * @author chenyubo10665 2026/11/01
 */
class AiClient(
    private val baseUrl: String,
    private val apiKey: String
) {

    enum class Failure {
        AUTH, QUOTA, TIMEOUT, NETWORK, FORMAT, UNKNOWN,
        /** The endpoint path is wrong (404): the URL, not the model, is off. */
        ENDPOINT,
        /** The provider rejected the request payload (400/422). */
        REQUEST
    }

    class AiException(val kind: Failure, message: String) : Exception(message)

    /**
     * A non-200 response, carrying the provider's own error text.
     *
     * Providers differ wildly in how they signal failure: some put it in the
     * status, some return 200 with an `error` object, some send HTML. Reading
     * the body (and the HTTP code) rather than guessing from keywords is what
     * makes "why did this fail" answerable.
     */
    class ApiHttpException(
        val statusCode: Int,
        val body: String,
        val url: String
    ) : Exception(buildString {
        append("HTTP $statusCode")
        val msg = runCatching {
            json.parseToJsonElement(body)
                .jsonObject["error"]
                ?.let { err -> (err as? JsonObject)?.get("message")?.toString() }
                ?.trim('"')
        }.getOrNull()
        if (!msg.isNullOrBlank()) append("：$msg")
        append("（$url）")
    }) {
        val kind: Failure
            get() = when (statusCode) {
                401, 403 -> Failure.AUTH
                404 -> Failure.ENDPOINT
                429 -> Failure.QUOTA
                400, 422 -> Failure.REQUEST
                in 500..599 -> Failure.NETWORK
                else -> Failure.UNKNOWN
            }
    }

    data class MessagePair(val user: String, val assistant: String)

    /** A model offered by the provider, plus whether it is a reasoning model. */
    data class AiModel(val id: String, val reasoning: Boolean = false)

    @Serializable
    private data class ModelList(val data: List<ModelEntry> = emptyList())

    @Serializable
    private data class ModelEntry(
        val id: String = "",
        /**
         * Reasoning support is advertised inconsistently: some providers send
         * a boolean, relay-style gateways send an object with effort levels.
         * Keep it raw and interpret it in [advertisesReasoning].
         */
        val reasoning: JsonElement? = null,
        @SerialName("supported_parameters") val supportedParameters: List<String>? = null
    )

    @Serializable
    private data class ChatResponse(
        val choices: List<Choice> = emptyList(),
        val error: ApiError? = null
    )

    @Serializable
    private data class Choice(
        val message: Message = Message(),
        @SerialName("finish_reason") val finishReason: String? = null
    )

    @Serializable
    private data class Message(
        val content: String? = null,
        @SerialName("tool_calls") val toolCalls: List<ToolCall>? = null
    )

    @Serializable
    data class ToolCall(
        val id: String = "",
        val type: String = "function",
        val function: FunctionCall = FunctionCall()
    )

    @Serializable
    data class FunctionCall(
        val name: String = "",
        val arguments: String = ""
    )

    /** A model reply that may either be final text or a batch of tool calls. */
    data class Turn(
        val content: String,
        val toolCalls: List<ToolCall> = emptyList()
    )

    /** One message in a tool-capable conversation. */
    data class ToolMessage(
        val role: String,
        val content: String?,
        val toolCallId: String? = null,
        val toolCalls: List<ToolCall> = emptyList()
    )

    @Serializable
    private data class ApiError(val message: String = "")

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** How many tool rounds a single generation may use before we stop it. */
        const val MAX_TOOL_ROUNDS = 8

        /** Lenient parser for JSON fragments (tool schemas) we built ourselves. */
        object McpJson {
            internal fun parse(raw: String): kotlinx.serialization.json.JsonElement =
                runCatching { json.parseToJsonElement(raw) }
                    .getOrElse { JsonArray(emptyList()) }
        }

        /** Name fragments of models that are known to reason before answering. */
        private val REASONING_NAME_HINTS = listOf(
            "reason", "think", "o1", "o3", "o4", "r1", "qwq", "deepseek-v3.2"
        )

        /**
         * Name-based fallback for providers that expose no capability metadata.
         * Used by the config screen before any model list has been fetched.
         */
        fun guessReasoning(modelId: String): Boolean {
            val lower = modelId.lowercase()
            if (lower.isBlank()) return false
            return REASONING_NAME_HINTS.any { it in lower }
        }

        private val ERR_MAP = listOf(
            "invalid api key" to Failure.AUTH,
            "apikey" to Failure.AUTH,
            "unauthorized" to Failure.AUTH,
            "wrong api key" to Failure.AUTH,
            "insufficient_quota" to Failure.QUOTA,
            "quota" to Failure.QUOTA,
            "billing" to Failure.QUOTA,
            "out of credits" to Failure.QUOTA,
            "rate limit" to Failure.QUOTA,
            "429" to Failure.QUOTA,
            "http 429" to Failure.QUOTA
        )

        private fun classify(raw: String): Failure {
            val lower = raw.lowercase()
            for ((kw, f) in ERR_MAP) if (kw in lower) return f
            return Failure.UNKNOWN
        }
    }

    private val client = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = 90_000
            connectTimeoutMillis = 15_000
        }
    }

    private val base = baseUrl.trim().trimEnd('/')

    /**
     * Whether the configured URL already points at the API root.
     *
     * Users paste whatever the provider told them: `https://x/v1`,
     * `https://x/v1/`, or a bare `https://x`. OpenAI-style providers always
     * live under `/v1`, so append it when it is missing instead of guessing
     * (or silently 404-ing because of a doubled slash).
     */
    private val apiBase: String = run {
        val b = base
        val trimmed = b.trimEnd('/')
        when {
            trimmed.endsWith("/v1") -> trimmed
            // A bare host (or one ending in a non-API path) gets /v1 appended.
            else -> "$trimmed/v1"
        }
    }

    /**
     * The models offered by the provider.
     *
     * The response body is decoded by hand: this client deliberately does not
     * install Ktor's ContentNegotiation plugin, so `resp.body<T>()` cannot work
     * here and would always throw. Failing silently is also not acceptable any
     * more - callers need to tell the user *why* a query failed - so problems
     * are reported as [AiException] rather than collapsed into an empty list.
     */
    suspend fun listModels(): List<AiModel> {
        val url = "$apiBase/models"
        val resp = try {
            client.get(url) {
                header(HttpHeaders.Authorization, "Bearer $apiKey")
            }
        } catch (e: Exception) {
            throw AiException(Failure.NETWORK, e.message.orEmpty())
        }
        val code = resp.status.value
        val text = runCatching { resp.body<String>() }.getOrDefault("")
        android.util.Log.d(
            "AiClient",
            "listModels url=$url code=$code bodyLen=${text.length} " +
                "head=${text.take(80).replace("\n", " ")}"
        )
        if (code != 200) throw ApiHttpException(code, text, url)
        val list = runCatching { json.decodeFromString<ModelList>(text) }.getOrNull()
            ?: throw AiException(Failure.FORMAT, text.take(240))
        val models = list.data
            .filter { it.id.isNotBlank() }
            .map { entry -> AiModel(entry.id, reasoning = entry.advertisesReasoning()) }
            .distinctBy { it.id }
        if (models.isEmpty()) throw AiException(Failure.FORMAT, text.take(240))
        return models
    }

    /**
     * Whether the model is known to think before answering. Providers rarely
     * say so; when nothing is advertised we fall back to a name heuristic so
     * the UI can still offer sensible affordances instead of pretending.
     */
    private fun ModelEntry.advertisesReasoning(): Boolean {
        when (val raw = reasoning) {
            is JsonPrimitive -> if (raw.content.toBooleanStrictOrNull() != null) {
                return raw.content.toBooleanStrictOrNull()!!
            }
            is JsonObject -> {
                // {"efforts":[...]} or {"supported":true}: either way it reasons.
                if (raw["efforts"] is JsonArray) return true
                if ((raw["supported"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() == true) {
                    return true
                }
            }
            else -> Unit
        }
        val params = supportedParameters.orEmpty().map { it.lowercase() }
        if (params.any { it.contains("reason") }) return true
        return guessReasoning(id)
    }

    /**
     * Sends a chat completion. [thinking] is 0/1/2 (low/medium/high). For
     * reasoning-capable models the level is forwarded as the provider's own
     * `reasoning_effort` knob; otherwise it only nudges temperature, which is
     * the most a plain chat model can honour. Providers that do not recognise
     * an extra field ignore it, so sending both is safe.
     */
    suspend fun chat(
        system: String,
        history: List<MessagePair>,
        user: String,
        thinking: Int,
        model: String
    ): String {
        val messages = mutableListOf<JsonObject>()
        messages += roleMsg("system", system)
        history.forEach { h ->
            messages += roleMsg("user", h.user)
            messages += roleMsg("assistant", h.assistant)
        }
        messages += roleMsg("user", user)

        val payload = buildJsonObject {
            put("model", model)
            put("messages", JsonArray(messages))
            put("temperature", when (thinking) { 0 -> 0.2; 1 -> 0.5; else -> 0.8 })
            put("reasoning_effort", when (thinking) { 0 -> "low"; 1 -> "medium"; else -> "high" })
        }

        val resp = client.post("$apiBase/chat/completions") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $apiKey")
            setBody(payload.toString())
        }
        val code = resp.status.value
        val text = runCatching { resp.body<String>() }.getOrDefault("")
        if (code != 200) throw ApiHttpException(code, text, "$apiBase/chat/completions")
        val parsed = runCatching { json.decodeFromString<ChatResponse>(text) }.getOrNull()
        parsed?.error?.let { e ->
            throw AiException(classify(e.message), e.message)
        }
        val content = parsed?.choices?.firstOrNull()?.message?.content
        if (content.isNullOrBlank()) {
            throw AiException(Failure.FORMAT, "empty assistant content")
        }
        return content
    }

    /**
     * Runs a tool-capable conversation to completion.
     *
     * The model may answer with text (done) or with `tool_calls` (run them,
     * append the results, ask again) up to [maxRounds]. [onToolCall] receives
     * (toolName, argumentsJson) and returns the result text to hand back; it
     * is also where the consent check happens, so a refusal comes back as an
     * ordinary tool result rather than an exception.
     *
     * Returns the final assistant text. Throws [AiException] on transport
     * problems, like [chat].
     */
    suspend fun chatWithTools(
        system: String,
        user: String,
        model: String,
        thinking: Int,
        toolsJson: String,
        maxRounds: Int = MAX_TOOL_ROUNDS,
        onToolCall: suspend (String, String) -> String
    ): String {
        val messages = mutableListOf<JsonObject>()
        messages += roleMsg("system", system)
        messages += roleMsg("user", user)

        repeat(maxRounds) { round ->
            val payload = buildJsonObject {
                put("model", model)
                put("messages", JsonArray(messages))
                put("temperature", when (thinking) { 0 -> 0.2; 1 -> 0.5; else -> 0.8 })
                put("reasoning_effort", when (thinking) { 0 -> "low"; 1 -> "medium"; else -> "high" })
                put("tools", McpJson.parse(toolsJson))
                put("tool_choice", "auto")
            }

            val resp = client.post("$apiBase/chat/completions") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer $apiKey")
                setBody(payload.toString())
            }
            val code = resp.status.value
            val text = runCatching { resp.body<String>() }.getOrDefault("")
            if (code != 200) throw ApiHttpException(code, text, "$apiBase/chat/completions")
            val parsed = runCatching { json.decodeFromString<ChatResponse>(text) }.getOrNull()
            if (parsed == null) {
                android.util.Log.d("AiClient", "decode failed, body len=${text.length}")
            }
            parsed?.error?.let { e -> throw AiException(classify(e.message), e.message) }
            val message = parsed?.choices?.firstOrNull()?.message
                ?: throw AiException(Failure.FORMAT, "no choices in response")
            val calls = message.toolCalls.orEmpty()
            android.util.Log.d("AiClient", "round=$round toolCalls=${calls.size}")

            if (calls.isEmpty()) {
                val content = message.content
                if (content.isNullOrBlank()) {
                    throw AiException(Failure.FORMAT, "empty assistant content")
                }
                return content
            }

            // Record the assistant turn that requested the calls, then answer
            // each one. The ids must line up or the provider rejects the回传.
            messages += buildJsonObject {
                put("role", "assistant")
                put("content", message.content.orEmpty())
                put("tool_calls", buildJsonArray {
                    calls.forEach { call ->
                        add(buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", call.function.name)
                                put("arguments", call.function.arguments)
                            })
                        })
                    }
                })
            }
            calls.forEach { call ->
                val output = runCatching { onToolCall(call.function.name, call.function.arguments) }
                    .getOrElse { "工具执行异常：${it.message}" }
                messages += buildJsonObject {
                    put("role", "tool")
                    put("tool_call_id", call.id)
                    put("content", output)
                }
            }
            // loop continues: the model now sees the results
        }
        throw AiException(Failure.FORMAT, "工具调用轮次超过 $maxRounds 轮，已停止")
    }

    private fun roleMsg(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    fun close() {
        client.close()
    }
}