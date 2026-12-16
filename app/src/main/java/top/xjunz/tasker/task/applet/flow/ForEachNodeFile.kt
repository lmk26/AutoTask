/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Loop
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskScopedMemory
import java.io.File

/**
 * 「遍历%s」 — walk every file under a directory and run the body once per file.
 *
 * The option used to be backed by `FileAction(ACTION_ITERATE)`, which is an *Action*: it collected
 * the file list, kept only `firstOrNull()` and stopped. A rule written as
 * 「遍历文件夹 → 如果 文件路径匹配正则 → 移动文件」 therefore only ever looked at one file, and the
 * referent at index 2 handed back `currentLine` (always null for that action) instead of the path —
 * so the condition never matched at all.
 *
 * Being a [Loop] this runs its body for each file, and the referent indices match the option
 * registration in `FileActionRegistry.iterateDirectory`:
 *
 *  * `0` — 目录路径 (the directory being walked; declared via `thisArgAsResult()`)
 *  * `1` — 最大遍历深度
 *  * `2` — 当前遍历的文件路径
 *
 * @author chenyubo10665 2026/11/28
 */
class ForEachNodeFile : Loop(), Referent {

    private var currentFile: String? = null

    private var currentDir: String? = null

    private var maxDepth: Int = -1

    override fun onPrepareApply(runtime: TaskRuntime) {
        super.onPrepareApply(runtime)
        runtime.registerReferent(this)
    }

    override fun onPostApply(runtime: TaskRuntime) {
        super.onPostApply(runtime)
        currentFile = null
        currentDir = null
    }

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val path = (runCatching { getArgument(0, runtime) as? String }.getOrNull()
            ?: (firstValue as? String)) ?: return AppletResult.EMPTY_FAILURE
        maxDepth = parseMaxDepth(runCatching { getArgument(1, runtime) }.getOrNull())
        val root = File(path)
        if (!root.exists()) return AppletResult.failed(path)
        currentDir = path

        val files = ArrayList<String>()
        withContext(Dispatchers.IO) {
            collect(root, files, 0)
        }
        // Deterministic order keeps repeated runs comparable in logs and tests.
        files.sort()

        // Only new files are handed to the body; see [ProcessedFileCursor] for why this is
        // keyed on path + file identity and why a processed file is only recorded afterwards.
        val cursor = ProcessedFileCursor.slotFor(runtime)
        val newFiles = files.filterNot { cursor.isProcessed(File(it)) }

        try {
            for (file in newFiles) {
                currentFile = file
                super.applyFlow(runtime)
                // `currentCount` counts what the body actually saw, which is what the editor's
                // completion count should reflect.
                currentCount++
                // Recorded only after the body ran: a file that is never reached because of
                // `break`/cancellation stays unprocessed and is retried on the next launch instead
                // of being skipped forever. The body's own success is not visible here (a
                // non-matching 如果 makes the file "handled", which is what we want) — see the
                // trade-off documented on [ProcessedFileCursor.isProcessed].
                cursor.markProcessed(File(file))
                if (shouldBreak) break
            }
        } finally {
            cursor.prune(files.map(::File))
        }
        return AppletResult.EMPTY_SUCCESS
    }

    /**
     * Parse 最大遍历深度.
     *
     * The canvas stores arguments as text (`"1"`), so `getArgument(1) as? Int` silently yielded
     * `null` and every rule fell back to `-1` (unlimited) — which is exactly why the user saw
     * "1 and 999 behave the same". Accept an [Int], any [Number], or a numeric string; anything
     * missing/unparseable means "no limit" (the documented default).
     */
    private fun parseMaxDepth(raw: Any?): Int {
        val value = when (raw) {
            is Int -> raw
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        } ?: return UNLIMITED_DEPTH
        return if (value <= 0) UNLIMITED_DEPTH else value
    }

    /**
     * Depth semantics (aligned with the editor hint
     * `tip_max_iteration_depth`: 「深度为1代表遍历当前目录所有直接子文件」):
     *
     *  * `1` — only the files directly inside the walked directory (no descent),
     *  * `2` — that plus the files one level down,
     *  * `0`/negative — no limit (recursive). The editor's range starts at 1, so 0 only appears
     *    in hand-edited or legacy files.
     *
     * The old code tested `maxDepth in 0..depth` *before* listing, so depth 1 already descended
     * one level and "1 file level" was really two. Testing after listing makes `depth` the number
     * of directory levels already entered, which matches the hint.
     */
    private fun collect(dir: File, out: MutableList<String>, depth: Int) {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        val canDescend = maxDepth == UNLIMITED_DEPTH || depth + 1 < maxDepth
        for (child in children) {
            if (child.isDirectory) {
                if (canDescend) collect(child, out, depth + 1)
            } else {
                out.add(child.absolutePath)
            }
        }
    }

    /**
     * Referent indices follow the option registration, but index 0 is deliberately **dynamic**:
     *
     *  * `0` — 文件夹路径: inside the loop body this is the CURRENT FILE, matching what the
     *    closed-source original hands back (a rule written as 「遍历文件夹 → 移动 文件夹路径」 has to
     *    move the individual files, not the folder it is walking). Outside the body — i.e. before
     *    the first child runs — it falls back to the directory, so the "then" entry point still
     *    reads sensibly.
     *  * `1` — 最大遍历深度
     *  * `2` — 当前遍历的文件路径 (always the current file; kept for new rules)
     */
    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (which) {
            0 -> currentFile
                ?: currentDir
                ?: runCatching { getArgument(0, runtime) as? String }.getOrNull()
            1 -> maxDepth
            2 -> currentFile
            // Loop does not implement Referent, so there is no `super` to defer to. Returning null
            // is safer than the interface default, which throws: an out-of-range index should make
            // one condition fail, not kill the task.
            else -> null
        }
    }

    companion object {

        /** `maxDepth` sentinel meaning "walk everything". */
        const val UNLIMITED_DEPTH = -1
    }
}

/**
 * Remembers which files this task has already handed to the loop body, so a rule such as
 * 「微信保存图片 → 遍历文件夹 → 移动匹配的文件」 does not re-move the whole history the next time
 * it fires.
 *
 * Design notes (the three options in the issue):
 *
 *  * **A (path cursor) was chosen over B (mtime)** because mtime cannot distinguish "already
 *    processed" from "modified since"; a file touched by another app would be processed twice,
 *    and a file created with an *older* mtime (copy/unpack/`cp -p`) would be skipped forever.
 *    The cursor is exact: a path is either recorded or not.
 *  * **C (record only after success) is honoured**: [markProcessed] is called after the body ran,
 *    never before the walk, so a file that is never reached because of `break`/cancellation stays
 *    unprocessed. It cannot be perfectly transactional — the body's own success is not visible
 *    here (a non-matching `如果` makes the file "handled", which is what we want) — see the
 *    trade-off documented in `applyFlow`.
 *  * Storage is [TaskScopedMemory], i.e. the task's own `registry`: it survives launches (a
 *    `TaskRuntime` and its `ValueRegistry` are recycled after every launch) but is dropped when
 *    the task is edited/reloaded, which is the predictable "editing resets the cursor" behaviour.
 *  * **No missed files**: the cursor only ever *skips*, never hides new paths, and [prune] drops
 *    entries for files that no longer exist so a delete + recreate of the same path is seen as new.
 */
class ProcessedFileCursor private constructor(
    /** absolute path -> `(lastModified, length)` seen when it was processed. */
    private val processed: MutableMap<String, Long>,
) {

    /**
     * A file counts as processed only when its path **and** its identity are unchanged. Comparing
     * `(lastModified, length)` instead of just the path is what makes delete+recreate detectable:
     * a recreated file has a new mtime, so it is handed to the body again. This is deliberately
     * *not* used to skip "modified since" files that were never processed — the map holds only
     * files that were already handled, so editing a file in place also re-processes it, which is
     * the safer side for a rule that moves files.
     */
    fun isProcessed(file: File): Boolean {
        val stamp = processed[file.absolutePath] ?: return false
        return stamp == stampOf(file)
    }

    /** @return true when this call actually recorded the file. */
    fun markProcessed(file: File): Boolean {
        return processed.put(file.absolutePath, stampOf(file)) == null
    }

    /**
     * Drop entries for files that no longer exist (or were replaced), keeping the map
     * proportional to the directory rather than to the task's entire history.
     */
    fun prune(present: Collection<File>) {
        if (processed.isEmpty()) return
        val alive = present.associate { it.absolutePath to stampOf(it) }
        processed.keys.retainAll { alive[it] == processed[it] }
    }

    /** @return how many paths the cursor currently remembers (used by the tests). */
    val size: Int get() = processed.size

    companion object {

        /**
         * Distinct from every other `TaskScopedMemory` key. The value is only read/written while
         * this task's launch is running, and a resident task's launches are single-flight, so the
         * plain [HashMap] needs no extra locking.
         */
        private const val KEY = 0x46454E46 // "FENF"

        /** `(lastModified shl 32) xor length`, cheap enough to compute per file. */
        private fun stampOf(file: File): Long =
            (file.lastModified() shl 32) xor (file.length() and 0xFFFFFFFFL)

        fun slotFor(runtime: TaskRuntime): ProcessedFileCursor {
            return TaskScopedMemory.slot(runtime, KEY) { ProcessedFileCursor(HashMap()) }
        }
    }
}
