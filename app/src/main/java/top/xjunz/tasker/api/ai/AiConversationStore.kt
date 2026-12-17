/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.api.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import top.xjunz.tasker.app
import java.io.File

/**
 * One stored AI conversation worth keeping: what the user asked, what the
 * tools did, and what came back.
 *
 * Why keep it: an AI-assisted edit is not reproducible after the fact. If the
 * generated rules turned out wrong two days later, the only way to understand
 * why is to see the request and the tool log that produced them.
 *
 * Records are opt-in (the "keep this record" switch) and capped, because
 * conversations contain task contents and are the largest thing we would
 * otherwise silently accumulate.
 *
 * @author chenyubo10665 2026/11/04
 */
object AiConversationStore {

    @Serializable
    data class Entry(
        val id: String,
        val timestamp: Long,
        @SerialName("task") val taskTitle: String,
        @SerialName("request") val userRequest: String,
        @SerialName("plan") val planTitle: String,
        @SerialName("summary") val summary: String,
        /** Tool calls in call order: "name → one-line outcome". */
        val toolLog: List<String> = emptyList(),
        @SerialName("kept") val kept: Boolean = true
    )

    private const val FILE_NAME = "ai_conversations.json"
    private const val MAX_ENTRIES = 60

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private fun file(): File = File(app.filesDir, FILE_NAME)

    /** Newest first. Never throws: a corrupt file means "no history". */
    fun all(): List<Entry> = runCatching {
        val f = file()
        if (!f.exists()) return emptyList()
        json.decodeFromString<List<Entry>>(f.readText())
            .sortedByDescending { it.timestamp }
    }.getOrDefault(emptyList())

    /** Most recent entry for a task, or null. */
    fun latestFor(taskTitle: String): Entry? =
        all().firstOrNull { it.taskTitle == taskTitle }

    fun add(entry: Entry) {
        try {
            val current = all().toMutableList()
            current.add(0, entry)
            val trimmed = current.take(MAX_ENTRIES)
            file().writeText(json.encodeToString(trimmed))
        } catch (_: Throwable) {}
    }

    fun remove(id: String) {
        try {
            val kept = all().filterNot { it.id == id }
            file().writeText(json.encodeToString(kept))
        } catch (_: Throwable) {}
    }

    fun clear() {
        try { file().delete() } catch (_: Throwable) {}
    }

    fun isEmpty(): Boolean = all().isEmpty()
}
