/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai.mcp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The MCP wire types we actually use. Kept deliberately small: a tool is a
 * JSON-Schema-described callable, a call returns text content plus an error flag.
 *
 * @author chenyubo10665 2026/11/03
 */
object McpTypes {

    /** How risky a tool is - drives the confirmation policy. */
    enum class Risk {
        /** Read-only or trivially reversible. Auto-approved. */
        SAFE,
        /** Changes device state but is easy to undo or is what the user asked for. */
        NORMAL,
        /** Destructive or privileged (force-stop, shell, shutdown). Always re-confirmed. */
        DANGEROUS;

        val needsSecondConfirm: Boolean get() = this == DANGEROUS
    }

    /** A callable tool. [handler] receives validated arguments. */
    class Tool(
        val name: String,
        val description: String,
        val risk: Risk,
        val inputSchema: JsonObject,
        val requiredPermission: String? = null,
        /**
         * Turns the arguments into a one-line "what exactly is about to happen"
         * summary for the confirmation dialog. A user approving a shell command
         * deserves to see the command, not just the tool's name.
         */
        val summarize: (JsonObject) -> String? = { null },
        val handler: suspend (JsonObject) -> String
    ) {
        fun toJson(): JsonObject = buildJsonObject {
            put("name", name)
            put("description", description)
            put("inputSchema", inputSchema)
            // Non-standard but harmless: lets a client show a risk badge.
            put("annotations", buildJsonObject {
                put("readOnlyHint", risk == Risk.SAFE)
                put("destructiveHint", risk == Risk.DANGEROUS)
            })
        }
    }

    sealed class ContentBlock {
        data class Text(val text: String) : ContentBlock()
    }

    data class CallResult(val content: List<ContentBlock>, val isError: Boolean) {
        fun toJson(): JsonObject = buildJsonObject {
            put("content", buildJsonArray {
                content.forEach { block ->
                    when (block) {
                        is ContentBlock.Text -> add(buildJsonObject {
                            put("type", "text")
                            put("text", block.text)
                        })
                    }
                }
            })
            put("isError", isError)
        }
    }

    /** Builds an object schema; [properties] maps name -> schema fragment. */
    fun objectSchema(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList(),
        allowAdditional: Boolean = false
    ): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(properties))
        put("required", JsonArray(required.map { JsonPrimitive(it) }))
        put("additionalProperties", JsonPrimitive(allowAdditional))
    }

    fun prop(
        type: String,
        description: String,
        minimum: Double? = null,
        maximum: Double? = null,
        enumValues: List<String>? = null,
        default: JsonElement? = null
    ): JsonObject = buildJsonObject {
        put("type", type)
        put("description", description)
        if (minimum != null) put("minimum", JsonPrimitive(minimum))
        if (maximum != null) put("maximum", JsonPrimitive(maximum))
        if (enumValues != null) {
            put("enum", JsonArray(enumValues.map { JsonPrimitive(it) }))
        }
        if (default != null) put("default", default)
    }

    internal fun JsonObject.boolOrNullCompat(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
}
