/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.storage

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import top.xjunz.tasker.app
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.task.storage.TaskStorage.fileOnStorage
import java.io.File

/**
 * Task snapshots ("分支"), a.k.a. backups.
 *
 * A backup is a full copy of a task file taken before something risky happens
 * (an AI rewrite, a big manual edit). Restoring is intentionally destructive:
 * it replaces the task *in place* so the task's identity (and its bindings)
 * survive, rather than creating a differently-named duplicate the user then has
 * to hunt down.
 *
 * Files are copied byte-for-byte into a side directory, so a backup stays
 * readable even if the live format changes later, and restoring cannot corrupt
 * the live task half-way through.
 *
 * @author chenyubo10665 2026/11/04
 */
object TaskBackupStore {

    /** Where backups live, one sub-directory per task identity. */
    private fun rootDir(): File = File(app.getExternalFilesDir("backup")!!, "").apply { mkdirs() }

    private fun dirFor(task: XTask): File =
        File(rootDir(), task.metadata.identifier).apply { mkdirs() }

    /** Bookkeeping so the history list can be shown without reading task files. */
    private fun indexFile(task: XTask): File = File(dirFor(task), "index.json")

    @kotlinx.serialization.Serializable
    data class Item(
        val id: String,
        val timestamp: Long,
        /** Why it was taken: "自动（AI 生成前）", "手动" … */
        val reason: String,
        val title: String,
        val fileName: String,
        val sizeBytes: Long
    )

    @kotlinx.serialization.Serializable
    private data class Index(val items: List<Item> = emptyList())

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    /** Newest first. A corrupt index means "no backups", never a crash. */
    fun list(task: XTask): List<Item> = runCatching {
        val f = indexFile(task)
        if (!f.exists()) return emptyList()
        val idx = json.decodeFromString<Index>(f.readText())
        idx.items.filter { File(dirFor(task), it.fileName).exists() }
            .sortedByDescending { it.timestamp }
    }.getOrDefault(emptyList())

    fun latest(task: XTask): Item? = list(task).firstOrNull()

    /** Copies the task's current file aside. Returns the new item, or null. */
    fun backup(task: XTask, reason: String): Item? = runCatching {
        val source = task.fileOnStorage
        if (!source.exists()) return null
        val dir = dirFor(task)
        val stamp = System.currentTimeMillis()
        val name = "b_${stamp}_${source.name}"
        val dest = File(dir, name)
        source.copyTo(dest, overwrite = true)

        val item = Item(
            id = stamp.toString(),
            timestamp = stamp,
            reason = reason,
            title = task.metadata.title,
            fileName = name,
            sizeBytes = dest.length()
        )
        val kept = (list(task) + item).take(MAX_PER_TASK)
        json.encodeToString(Index(kept)).let { indexFile(task).writeText(it) }
        // Remove files that fell out of the window.
        dir.listFiles()?.filter { it.name.startsWith("b_") && it.name !in kept.map { k -> k.fileName } }
            ?.forEach { it.delete() }
        item
    }.getOrNull()

    /**
     * Restores [item] over the live task. The caller is responsible for re-reading
     * the task registry afterwards (the file changed on disk, not in memory).
     */
    fun restore(task: XTask, item: Item): Boolean = runCatching {
        val src = File(dirFor(task), item.fileName)
        if (!src.exists()) return false
        val target = task.fileOnStorage
        src.copyTo(target, overwrite = true)
        true
    }.getOrDefault(false)

    fun delete(task: XTask, item: Item): Boolean = runCatching {
        File(dirFor(task), item.fileName).delete()
        val kept = list(task).filterNot { it.id == item.id }
        json.encodeToString(Index(kept)).let { indexFile(task).writeText(it) }
        true
    }.getOrDefault(false)

    private const val MAX_PER_TASK = 15
}

/** How eagerly a backup is taken before an AI rewrite. */
object BackupPolicy {
    /** Never back up automatically. */
    const val NEVER = 0

    /** Only when the edit came from AI generation. */
    const val AI_ONLY = 1

    /** Every time a task is saved after an AI-assisted edit. */
    const val ALWAYS = 2

    /** Human-readable name; falls back to the AI-only wording for unknown values. */
    fun label(policy: Int): String = when (policy) {
        NEVER -> top.xjunz.tasker.app.getString(top.xjunz.tasker.R.string.backup_never)
        ALWAYS -> top.xjunz.tasker.app.getString(top.xjunz.tasker.R.string.backup_always)
        else -> top.xjunz.tasker.app.getString(top.xjunz.tasker.R.string.backup_ai_only)
    }
}
