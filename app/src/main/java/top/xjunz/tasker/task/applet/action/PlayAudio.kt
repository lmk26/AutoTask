/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import android.media.MediaPlayer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.engine.applet.action.Action
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.task.applet.option.registry.isAffirmative
import kotlin.coroutines.resume

/**
 * Plays an audio file. When the "wait until completed" argument is set, the task blocks until the
 * audio finishes playing; otherwise the audio keeps playing in background so that a long audio can
 * be used as a background music while the rest of the task keeps running.
 *
 * @author xjunz 2023/11/06
 */
class PlayAudio : Action() {

    companion object {

        /**
         * Keeps track of the player started last time so that a new playback stops the previous
         * one instead of mixing them together.
         */
        private var previousPlayer: MediaPlayer? = null
    }

    override suspend fun apply(runtime: TaskRuntime): AppletResult {
        // getArgument() throws for arguments the user never filled in, so read both defensively:
        // the "wait until completed" flag is optional and existing tasks only carry the path.
        val source = runCatching { getArgument(0, runtime) }.getOrNull() as? String
            ?: return AppletResult.EMPTY_FAILURE
        val waitUntilCompleted = isAffirmative(
            runCatching { getArgument(1, runtime) }.getOrNull() as? String
        )
        previousPlayer?.let { player ->
            try {
                if (player.isPlaying) player.stop()
            } catch (_: Throwable) {}
            try { player.release() } catch (_: Throwable) {}
            previousPlayer = null
        }
        val player = MediaPlayer()
        return try {
            withContext(Dispatchers.IO) {
                val uri = Uri.parse(source)
                when {
                    source.startsWith("content://") || source.startsWith("file://") -> {
                        val descriptor = ContextBridge.getContext().contentResolver
                            .openAssetFileDescriptor(uri, "r")
                            ?: error("Cannot open $source")
                        descriptor.use {
                            if (it.declaredLength >= 0) {
                                player.setDataSource(it.fileDescriptor, it.startOffset, it.declaredLength)
                            } else {
                                player.setDataSource(it.fileDescriptor)
                            }
                        }
                    }

                    else -> player.setDataSource(source)
                }
                player.prepare()
            }
            player.start()
            if (waitUntilCompleted) {
                suspendCancellableCoroutine { continuation ->
                    player.setOnCompletionListener {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                    player.setOnErrorListener { _, what, extra ->
                        if (continuation.isActive) {
                            continuation.resume(Unit)
                        }
                        true
                    }
                    continuation.invokeOnCancellation {
                        try { player.stop() } catch (_: Throwable) {}
                    }
                }
                try { player.release() } catch (_: Throwable) {}
                AppletResult.EMPTY_SUCCESS
            } else {
                previousPlayer = player
                player.setOnCompletionListener {
                    try { it.release() } catch (_: Throwable) {}
                    if (previousPlayer === it) previousPlayer = null
                }
                AppletResult.EMPTY_SUCCESS
            }
        } catch (e: Exception) {
            try { player.release() } catch (_: Throwable) {}
            AppletResult.failed(e.message ?: e.toString())
        }
    }
}
