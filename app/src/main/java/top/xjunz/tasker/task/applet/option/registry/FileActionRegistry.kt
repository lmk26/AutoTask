/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import androidx.core.text.buildSpannedString
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.task.applet.action.FileAction
import top.xjunz.tasker.task.applet.flow.ForEachFile
import top.xjunz.tasker.task.applet.flow.ForEachNodeFile
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * @author xjunz 2023/09/21
 */
class FileActionRegistry(id: Int) : AppletOptionRegistry(id) {

    @AppletOrdinal(0x0001)
    val deleteFile = appletOption(R.string.format_delete) {
        FileAction(FileAction.ACTION_DELETE)
    }.withUnaryArgument<String>(
        R.string.file_path, R.string.file, variantValueType = VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult()
        .shizukuOnly()
        .hasCompositeTitle()

    @AppletOrdinal(0x0002)
    val copyFile = appletOption(R.string.format_copy_file) {
        FileAction(FileAction.ACTION_COPY)
    }.withUnaryArgument<String>(
        R.string.source_file_path,
        R.string.file,
        VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withUnaryArgument<String>(
        R.string.destination_file_path,
        R.string.specified_destination,
        VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withValuesDescriber { _, map ->
        buildSpannedString {
            val src = map[0] as? String
            if (src != null) {
                append(R.string.source_file_path.text)
                append(": ")
                append(src.foreColored())
            }
            val des = map[1] as? String
            if (des != null) {
                if (src != null) {
                    append('\n')
                }
                append(R.string.destination_file_path.text)
                append(": ")
                append(des.foreColored())
            }
        }
    }.withHelperText(R.string.tip_copy_file)
        .hasCompositeTitle()
        .shizukuOnly()

    @AppletOrdinal(0x0003)
    val moveFile = appletOption(R.string.format_move_file) {
        FileAction(FileAction.ACTION_RENAME)
    }.withUnaryArgument<String>(
        R.string.source_file_path,
        R.string.file,
        VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withUnaryArgument<String>(
        R.string.destination_file_path,
        R.string.specified_destination,
        VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withValuesDescriber { _, map ->
        buildSpannedString {
            val src = map[0] as? String
            if (src != null) {
                append(R.string.source_file_path.text)
                append(": ")
                append(src.foreColored())
            }
            val des = map[1] as? String
            if (des != null) {
                if (src != null) {
                    append('\n')
                }
                append(R.string.destination_file_path.text)
                append(": ")
                append(des.foreColored())
            }
        }
    }.withHelperText(R.string.tip_move_file)
        .hasCompositeTitle()
        .shizukuOnly()

    @AppletOrdinal(0x0004)
    val writeToFile = appletOption(R.string.format_write_to_file) {
        FileAction(FileAction.ACTION_WRITE)
    }.withUnaryArgument<String>(
        R.string.file_path, R.string.file, variantValueType = VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withUnaryArgument<String>(
        R.string.text_content, R.string.empty
    ).thisArgAsResult().withValueArgument<Int>(
        R.string.write_mode, VariantArgType.INT_FILE_WRITE_MODE
    ).withValuesDescriber { _, map ->
        buildSpannedString {
            val path = map[0] as? String
            val text = map[1] as? String
            if (path != null) {
                append(R.string.file_path.text)
                append(": ")
                append(path.foreColored())
            }
            if (text != null) {
                if (path != null) {
                    append('\n')
                }
                append(R.string.text_content.text)
                append(": ")
                append(text)
            }
        }
    }.withHelperText(R.string.tip_write_to_file)
        .hasCompositeTitle()
        .shizukuOnly()

    @AppletOrdinal(0x0005)
    val readFileLines = appletOption(R.string.file_read_lines) {
        FileAction(FileAction.ACTION_READ_LINES)
    }.withUnaryArgument<String>(
        R.string.file_path, R.string.file, variantValueType = VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withValueArgument<Int>(
        R.string.which_line, VariantArgType.INT_QUANTITY
    ).thisArgAsResult().withResult<String>(R.string.current_line)
        .hasCompositeTitle()
        .shizukuOnly()

    @AppletOrdinal(0x0006)
    val iterateDirectory = appletOption(R.string.format_iterate) {
        // Was FileAction(ACTION_ITERATE) — an Action, which only kept the first file instead of
        // walking the directory. A Loop is what "遍历" actually promises.
        ForEachNodeFile()
    }.withUnaryArgument<String>(
        R.string.directory_path, R.string.folder, variantValueType = VariantArgType.TEXT_FILE_PATH
    ).thisArgAsResult().withValueArgument<Int>(
        R.string.max_iteration_depth, VariantArgType.INT_QUANTITY
    ).thisArgAsResult().withResult<String>(R.string.current_file_path)
        .withHelperText(R.string.tip_max_iteration_depth)
        .hasCompositeTitle()
        .shizukuOnly()

    @AppletOrdinal(0x0007)
    val forEachFile = appletOption(R.string.for_each_file) {
        ForEachFile()
    }.withUnaryArgument<String>(
        R.string.folder_path, R.string.folder, VariantArgType.TEXT_FILE_PATH
    )
        // The folder being iterated is referable too: legacy task files from the closed-source
        // original record `rft = {0: "文件夹路径", 2: "当前遍历的文件路径"}`, so index 0 must be the
        // folder path and index 2 must be the current file. Declaring only the two "current"
        // results left index 0 wrong and index 2 out of range (Referent throws for unknown fields),
        // which made imported rules match against the wrong string and then fail.
        .thisArgAsResult()
        .withResult<Int>(R.string.current_child_count)
        .withResult<String>(R.string.current_file_path)
        .hasCompositeTitle()
        .shizukuOnly()
}