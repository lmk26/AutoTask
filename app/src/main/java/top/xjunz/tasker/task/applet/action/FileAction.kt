/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.xjunz.tasker.engine.applet.action.Action
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Referent
import top.xjunz.tasker.engine.runtime.TaskRuntime
import java.io.File

/**
 * @author xjunz 2023/10/15
 */
class FileAction(val action: Int) : Action(), Referent {

    companion object {
        const val ACTION_DELETE = 0
        const val ACTION_COPY = 1
        const val ACTION_RENAME = 2
        const val ACTION_WRITE = 3
        const val ACTION_READ_LINES = 4
        const val ACTION_ITERATE = 5

        const val MODE_OVERWRITE = 0
        const val MODE_APPEND = 1
        const val MODE_CLEAR_AND_WRITE = 2
    }

    private lateinit var firstFilePath: String

    private lateinit var secondFilePath: String

    private var currentLine: String? = null

    private var currentFile: String? = null

    /** Argument 1 for [ACTION_ITERATE]: the depth limit that was actually used. */
    private var iterationDepth: Int = 0

    /** Argument 1 for [ACTION_READ_LINES]: the line index that was actually read. */
    private var lineIndex: Int = 0

    override fun onPreApply(runtime: TaskRuntime) {
        super.onPreApply(runtime)
        firstFilePath = getArgument(0, runtime) as String
        if (action == ACTION_COPY || action == ACTION_RENAME) {
            secondFilePath = getArgument(1, runtime) as String
        }
        runtime.registerReferent(this)
    }

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        when (action) {
            ACTION_DELETE -> withContext(Dispatchers.IO) {
                File(firstFilePath).deleteRecursively()
            }

            ACTION_COPY -> withContext(Dispatchers.IO) {
                File(firstFilePath).copyRecursively(File(secondFilePath))
            }

            ACTION_RENAME -> withContext(Dispatchers.IO) {
                val destFile = File(secondFilePath)
                var dest = destFile
                if (destFile.exists() && destFile.isDirectory) {
                    dest = File(destFile, File(firstFilePath).name)
                }
                File(firstFilePath).renameTo(dest)
            }

            ACTION_WRITE -> {
                val text = getArgument(1, runtime) as? String ?: ""
                val mode = getArgument(2, runtime) as? Int ?: MODE_OVERWRITE
                withContext(Dispatchers.IO) {
                    val target = File(firstFilePath)
                    target.parentFile?.mkdirs()
                    when (mode) {
                        MODE_APPEND -> target.appendText(text)
                        MODE_CLEAR_AND_WRITE -> target.writeText(text)
                        else -> target.writeText(text)
                    }
                }
            }

            ACTION_READ_LINES -> {
                lineIndex = getArgument(1, runtime) as? Int ?: 0
                withContext(Dispatchers.IO) {
                    val lines = File(firstFilePath).readLines()
                    currentLine = lines.getOrNull(lineIndex)
                }
            }

            ACTION_ITERATE -> {
                iterationDepth = getArgument(1, runtime) as? Int ?: -1
                val iterated = ArrayList<String>()
                withContext(Dispatchers.IO) {
                    iterateFiles(File(firstFilePath), iterationDepth, iterated)
                }
                currentFile = iterated.firstOrNull()
            }

            else -> return AppletResult.EMPTY_FAILURE
        }
        return AppletResult.EMPTY_SUCCESS
    }

    private fun iterateFiles(dir: File, maxDepth: Int, out: MutableList<String>, depth: Int = 0) {
        if (maxDepth in 0..depth) return
        val children = dir.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                iterateFiles(child, maxDepth, out, depth + 1)
            } else {
                out.add(child.absolutePath)
            }
        }
    }

    /**
     * Referent indices are part of the task-file format: an applet stores its referents by index,
     * and the editor shows the names from the option registration. Both must describe the SAME
     * value, so the branches below follow the declared result order per action instead of one
     * fixed list:
     *
     * * `iterateDirectory` (「遍历%s」) declares 0=directory path, 1=max depth, 2=current file path.
     *   It used to hand back `currentLine` at index 2 — a field that is always null for this action —
     *   so a condition on 「当前遍历的文件路径」 never matched (the regex ran against null).
     * * `readFileLines` (「读取%s」) declares 0=file path, 1=which line, 2=current line.
     */
    override fun getReferredValue(which: Int, runtime: TaskRuntime): Any? {
        return when (action) {
            ACTION_ITERATE -> when (which) {
                0 -> firstFilePath
                1 -> iterationDepth
                2 -> currentFile
                else -> null
            }

            ACTION_READ_LINES -> when (which) {
                0 -> firstFilePath
                1 -> lineIndex
                2 -> currentLine
                else -> null
            }

            else -> when (which) {
                0 -> firstFilePath
                1 -> secondFilePath
                else -> null
            }
        }
    }

}
