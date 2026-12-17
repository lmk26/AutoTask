/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.SoundPool
import android.os.Build
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.engine.applet.action.ArgumentAction
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * Plays audio: short sound effects via [SoundPool], long audio via
 * [MediaPlayer], system ringtones via [Ringtone].
 *
 * @author xjunz 2024/11/10
 */
class MediaAction(private val mode: Int) : ArgumentAction() {

    companion object {
        const val MODE_SOUND_POOL = 0
        const val MODE_MEDIA_PLAYER = 1
        const val MODE_SYSTEM_RINGTONE = 2
        const val MODE_STOP_ALL = 3

        private val activePlayers = mutableListOf<MediaPlayer>()

        private val activeRingtones = mutableListOf<Ringtone>()

        @Synchronized
        fun stopAll() {
            activePlayers.forEach { try { it.stop() } catch (_: Throwable) {} }
            activePlayers.clear()
            activeRingtones.forEach { try { it.stop() } catch (_: Throwable) {} }
            activeRingtones.clear()
        }
    }

    private fun newSoundPool(): SoundPool {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            SoundPool.Builder().setAudioAttributes(attrs).setMaxStreams(4).build()
        } else {
            @Suppress("DEPRECATION")
            SoundPool(4, AudioManager.STREAM_MUSIC, 0)
        }
    }

    private fun playSoundPool(filePath: String, maxVolume: Int): AppletResult {
        val pool = newSoundPool()
        val volume = maxVolume.coerceIn(0, 100) / 100f
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                pool.play(sampleId, volume, volume, 1, 0, 1f)
            }
        }
        val loadId = pool.load(filePath, 1)
        if (loadId == 0) {
            pool.release()
            return AppletResult.failed("Failed to load audio: $filePath")
        }
        return AppletResult.EMPTY_SUCCESS
    }

    private suspend fun playMediaPlayer(filePath: String, waitCompletion: Boolean): AppletResult {
        return runCatching {
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                setDataSource(filePath)
                prepare()
                start()
            }
            activePlayers.add(player)
            if (waitCompletion) {
                val future = CompletableFuture<Unit>()
                player.setOnCompletionListener { future.complete(Unit) }
                future.get()
                activePlayers.remove(player)
            }
            AppletResult.EMPTY_SUCCESS
        }.getOrElse {
            AppletResult.failed(it.message ?: "Play failed")
        }
    }

    override suspend fun doAction(args: Array<Any?>, runtime: TaskRuntime): AppletResult {
        return when (mode) {
            MODE_SOUND_POOL -> {
                val filePath = args[0] as? String ?: return AppletResult.failed("No audio file")
                if (!File(filePath).exists()) {
                    AppletResult.failed("File not exists: $filePath")
                } else {
                    playSoundPool(filePath, (args[1] as? Int) ?: 100)
                }
            }

            MODE_MEDIA_PLAYER -> {
                val filePath = args[0] as? String ?: return AppletResult.failed("No audio file")
                if (!File(filePath).exists()) {
                    AppletResult.failed("File not exists: $filePath")
                } else {
                    playMediaPlayer(filePath, (args[1] as? Int) == 1)
                }
            }

            MODE_SYSTEM_RINGTONE -> runCatching {
                val ringtone =
                    RingtoneManager.getRingtone(
                        ContextBridge.getContext(),
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                    )
                activeRingtones.add(ringtone)
                ringtone.play()
                AppletResult.EMPTY_SUCCESS
            }.getOrElse {
                AppletResult.failed(it.message ?: "Ringtone not found")
            }

            MODE_STOP_ALL -> {
                stopAll()
                AppletResult.EMPTY_SUCCESS
            }

            else -> AppletResult.EMPTY_FAILURE
        }
    }
}