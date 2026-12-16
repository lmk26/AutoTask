/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.action.NotificationAction
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * Notification actions: posting & clearing status-bar notifications.
 *
 * @author xjunz 2024/11/10
 */
class NotificationActionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray
        get() = intArrayOf(R.string.notification_actions)

    @AppletOrdinal(0x0000)
    val postNotification = appletOption(R.string.post_notification) {
        NotificationAction(NotificationAction.ACTION_POST)
    }.withValueArgument<String>(R.string.notification_title)
        .withValueArgument<String>(R.string.notification_content)
        .withValuesDescriber { _, values ->
            val title = values[0] as? String
            val content = values[1] as? String
            if (title.isNullOrEmpty() && content.isNullOrEmpty()) {
                R.string.post_notification.str
            } else {
                R.string.format_notification.format(
                    title.orEmpty().foreColored(), content.orEmpty()
                )
            }
        }

    @AppletOrdinal(0x0100)
    val clearAllNotifications = appletOption(R.string.clear_all_notifications) {
        NotificationAction(NotificationAction.ACTION_CLEAR_ALL)
    }
}