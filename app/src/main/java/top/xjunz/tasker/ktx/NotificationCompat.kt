/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ktx

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * Creates the notification channel [id] on Android 8.0 (API 26) and above.
 *
 * Notification channels do not exist before API 26, so calling
 * [NotificationManager.createNotificationChannel] directly kills the process
 * with [NoClassDefFoundError] on Android 7.x devices when the service is
 * started (minSdk of this app is 24).
 *
 * @author xjunz 2024/02/01
 */
fun Context.ensureNotificationChannel(
    id: String,
    name: CharSequence,
    importance: Int = NotificationManager.IMPORTANCE_LOW
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
    manager.createNotificationChannel(NotificationChannel(id, name, importance))
}

/**
 * Creates a [Notification.Builder] bound to the channel [channelId] on API 26+,
 * and a plain channel-less builder on API 24/25, where the channel-aware
 * constructor does not exist yet.
 *
 * @author xjunz 2024/02/01
 */
fun Context.notificationBuilder(channelId: String): Notification.Builder {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Notification.Builder(this, channelId)
    } else {
        @Suppress("DEPRECATION")
        Notification.Builder(this)
    }
}
