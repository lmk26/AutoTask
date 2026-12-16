/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.action.MediaAction
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * Media operations: playing sound effects / music / system ringtones.
 *
 * @author xjunz 2024/11/10
 */
class MediaActionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray
        get() = intArrayOf(R.string.media_operations)

    @AppletOrdinal(0x0000)
    val playSound = appletOption(R.string.play_sound) {
        MediaAction(MediaAction.MODE_SOUND_POOL)
    }.withValueArgument<String>(R.string.audio_file_path, VariantArgType.TEXT_AUDIO_FILE)
        .withValueArgument<Int>(R.string.max_volume, VariantArgType.INT_PERCENT)
        .withValuesDescriber { _, values ->
            val file = values[0] as? String
            val volume = values[1] as? Int ?: 100
            if (file == null) {
                R.string.play_sound.str
            } else {
                R.string.format_play_sound_desc.format(
                    file.substringAfterLast('/').foreColored(),
                    "$volume%".foreColored()
                )
            }
        }
        .withHelperText(R.string.help_play_sound)

    @AppletOrdinal(0x0001)
    val playMusic = appletOption(R.string.play_music) {
        MediaAction(MediaAction.MODE_MEDIA_PLAYER)
    }.withValueArgument<String>(R.string.audio_file_path, VariantArgType.TEXT_AUDIO_FILE)
        .withValueArgument<Int>(R.string.wait_play_completion, VariantArgType.NONE)
        .withValuesDescriber { _, values ->
            val file = values[0] as? String
            if (file == null) {
                R.string.play_music.str
            } else {
                R.string.format_play_music_desc.format(file.substringAfterLast('/').foreColored())
            }
        }
        .withHelperText(R.string.help_play_music)

    @AppletOrdinal(0x0002)
    val playSystemRingtone = appletOption(R.string.play_system_ringtone) {
        MediaAction(MediaAction.MODE_SYSTEM_RINGTONE)
    }

    @AppletOrdinal(0x0100)
    val stopAllAudios = appletOption(R.string.stop_all_audios) {
        MediaAction(MediaAction.MODE_STOP_ALL)
    }
}