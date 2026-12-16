/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.content.Context
import android.media.AudioManager
import android.os.Build
import rikka.shizuku.SystemServiceHelper
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.ktx.execShellCmd

/**
 * Volume control: read & adjust per-stream volume.
 * Uses shell commands (cmd media_session) for reliable control in privileged mode.
 *
 * @author xjunz 2024/11/10
 */
object AudioManagerBridge {

    private val audioManager: AudioManager by lazy {
        ContextBridge.getContext().getSystemService(AudioManager::class.java)
    }

    const val STREAM_MEDIA = AudioManager.STREAM_MUSIC
    const val STREAM_RINGTONE = AudioManager.STREAM_RING
    const val STREAM_NOTIFICATION = AudioManager.STREAM_NOTIFICATION
    const val STREAM_VOICE_CALL = AudioManager.STREAM_VOICE_CALL

    /**
     * Maps array indices (from volume_streams) to actual AudioManager stream constants.
     * Index 0=媒体(STREAM_MUSIC), 1=铃声(STREAM_RING), 2=通知(STREAM_NOTIFICATION)
     */
    private val streamIndexMap = mapOf(
        0 to STREAM_MEDIA,
        1 to STREAM_RINGTONE,
        2 to STREAM_NOTIFICATION
    )

    private fun resolveStream(stream: Int): Int {
        return streamIndexMap[stream] ?: stream
    }

    fun getMaxVolume(stream: Int): Int = audioManager.getStreamMaxVolume(resolveStream(stream))

    fun getCurrentVolume(stream: Int): Int = audioManager.getStreamVolume(resolveStream(stream))

    fun getVolumePercent(stream: Int): Int {
        val actualStream = resolveStream(stream)
        val max = audioManager.getStreamMaxVolume(actualStream)
        if (max <= 0) return 0
        return audioManager.getStreamVolume(actualStream) * 100 / max
    }

    /**
     * Sets the volume of [stream] to [percent] (0-100).
     * Uses AudioManager.setStreamVolume with FLAG_ALLOW_RINGER_MODES for reliable control.
     */
    fun setVolumePercent(stream: Int, percent: Int): Boolean {
        val actualStream = resolveStream(stream)
        val max = audioManager.getStreamMaxVolume(actualStream)
        if (max <= 0) {
            TraceFileLog.log("setVolumePercent: max volume is 0, returning false")
            return false
        }
        val level = (percent.coerceIn(0, 100) * max / 100)
        TraceFileLog.log("setVolumePercent: stream=$stream actualStream=$actualStream percent=$percent max=$max level=$level")

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.setStreamVolume(actualStream, level, AudioManager.FLAG_ALLOW_RINGER_MODES)
            } else {
                audioManager.setStreamVolume(actualStream, level, 0)
            }
            val actual = getVolumePercent(stream)
            TraceFileLog.log("setVolumePercent: actual volume after set = $actual%")
            true
        } catch (e: Exception) {
            TraceFileLog.log("setVolumePercent: Exception: ${e.message}")
            false
        }
    }

    /**
     * Adjusts the volume of [stream] by [deltaPercent] (could be negative).
     */
    fun adjustVolumePercent(stream: Int, deltaPercent: Int): Boolean {
        val current = getVolumePercent(stream)
        val newPercent = current + deltaPercent
        TraceFileLog.log("adjustVolumePercent: stream=$stream current=$current% delta=$deltaPercent% new=$newPercent%")
        return setVolumePercent(stream, newPercent)
    }

    /**
     * Shows the system volume slider UI.
     */
    fun showVolumeAdjust(stream: Int) {
        audioManager.adjustStreamVolume(resolveStream(stream), AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
    }
}