/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.action

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.engine.applet.action.ArgumentAction
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.ktx.ensureNotificationChannel
import top.xjunz.tasker.ktx.notificationBuilder
import top.xjunz.tasker.service.currentService
import top.xjunz.shared.trace.logcat

/**
 * Posts or clears status-bar notifications of the host app.
 *
 * @author xjunz 2024/11/10
 */
class NotificationAction(private val action: Int) : ArgumentAction() {

    companion object {
        const val ACTION_POST = 0
        const val ACTION_CLEAR_ALL = 1

        private const val CHANNEL_ID = "tasker_posted"
    }

    private fun ensureChannel(context: Context, nm: NotificationManager) {
        context.ensureNotificationChannel(CHANNEL_ID, "自动任务", NotificationManager.IMPORTANCE_DEFAULT)
    }

    /**
     * The message the user gets when the runtime permission was never granted. Resolved from
     * *our* resource context: in the privileged process the action runs against a shell
     * package context, which cannot resolve this app's string resources.
     */
    private fun missingPermissionMessage(): String =
        runCatching {
            ContextBridge.getAppResourceContext().getString(R.string.notification_permission_required)
        }.getOrElse { "POST_NOTIFICATIONS permission is not granted" }

    /**
     * Tell the user *why* the action failed. Best effort only -- the action still reports
     * failure, because an overlay toast is not a status-bar notification and must not be
     * passed off as one.
     */
    private fun reportMissingPermission() {
        val msg = missingPermissionMessage()
        logcat("NotificationAction: $msg")
        try { currentService.overlayToastBridge.showOverlayToast(msg) } catch (_: Throwable) {}
    }

    override suspend fun doAction(args: Array<Any?>, runtime: TaskRuntime): AppletResult {
        val context = ContextBridge.getContext()
        val nm = context.getSystemService(NotificationManager::class.java)
        return when (action) {
            ACTION_POST -> {
                val title = args.getOrNull(0) as? String ?: ""
                val content = args.getOrNull(1) as? String ?: ""
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    reportMissingPermission()
                    AppletResult.failed(missingPermissionMessage())
                } else {
                    ensureChannel(context, nm)
                    val notification = context.notificationBuilder(CHANNEL_ID)
                        // A status-bar small icon must be monochrome; this vector is a
                        // single-path white glyph, same one the foreground services use.
                        .setSmallIcon(R.drawable.baseline_info_24)
                        .setContentTitle(title)
                        .setContentText(content)
                        .setAutoCancel(true)
                        .build()
                    nm.notify(System.currentTimeMillis().toInt(), notification)
                    AppletResult.EMPTY_SUCCESS
                }
            }

            ACTION_CLEAR_ALL -> {
                nm.cancelAll()
                AppletResult.EMPTY_SUCCESS
            }

            else -> AppletResult.EMPTY_FAILURE
        }
    }
}