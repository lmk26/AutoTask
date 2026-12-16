/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Loop
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import java.io.File

/**
 * Iterates over the files contained in the given folder, executing the child flow for each of
 * them. The file of the current round is exposed as a referent so that it can be referenced as a
 * file path inside the child flow.
 *
 * @author xjunz 2023/11/06
 */
class ForEachFile : Loop(), Referent {

    private var currentFile: File? = null

    /** The folder currently being iterated — referent index 0 (see [getReferredValue]). */
    private var currentFolder: File? = null

    override fun onPrepareApply(runtime: TaskRuntime) {
        super.onPrepareApply(runtime)
        runtime.registerReferent(this)
    }

    override fun onPostApply(runtime: TaskRuntime) {
        super.onPostApply(runtime)
        currentFile = null
        currentFolder = null
    }

    override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val path = (runCatching { getArgument(0, runtime) as? String }.getOrNull()
            ?: (firstValue as? String)) ?: return AppletResult.EMPTY_FAILURE
        val folder = File(path)
        if (!folder.isDirectory) {
            return AppletResult.failed(path)
        }
        currentFolder = folder
        val files = folder.listFiles() ?: return AppletResult.EMPTY_FAILURE
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile) continue
            currentFile = file
            super.applyFlow(runtime)
            currentCount++
            if (shouldBreak) break
        }
        return AppletResult.EMPTY_SUCCESS
    }

    /**
     * Referent indices must match the option registration in `FileActionRegistry.forEachFile`,
     * because a task file stores its referents by index:
     *
     *  * `0` — 文件夹路径 (the folder being iterated; declared via `thisArgAsResult()`)
     *  * `1` — 已遍历的项目数
     *  * `2` — 当前遍历的文件路径
     *
     * Legacy task files from the closed-source original use exactly `{0, 2}` for these two, so the
     * order is part of the file format, not a cosmetic choice.
     */
    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (which) {
            // Index 0 is 文件夹路径, and inside the body it resolves to the CURRENT FILE — the same
            // dynamic behaviour as ForEachNodeFile, and what legacy task files rely on when they
            // say 「遍历文件夹 → 移动 文件夹路径」. Outside the body it falls back to the folder.
            0 -> currentFile?.path
                ?: currentFolder?.path
                ?: runCatching { getArgument(0, runtime) as? String }.getOrNull()
            1 -> currentCount
            2 -> currentFile?.path
            // Loop has no Referent super to defer to; null fails the condition instead of throwing.
            else -> null
        }
    }
}
