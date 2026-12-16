/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.engine.applet.criterion.booleanCriterion
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.NotificationExistsCriterion
import top.xjunz.tasker.task.applet.criterion.NotificationTextCriterion
import top.xjunz.tasker.task.applet.value.VariantArgType
import top.xjunz.tasker.task.event.NotificationCache

/**
 * Notification criteria: matching recently received notifications by
 * owner app / title / content.
 *
 * @author xjunz 2024/11/10
 */
class NotificationCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray
        get() = intArrayOf(R.string.notification_criteria)

    @AppletOrdinal(0x0000)
    val whenNotificationExists = invertibleAppletOption(R.string.when_notification_exists) {
        NotificationExistsCriterion()
    }.withValueArgument<String>(R.string.notification_owner_app, VariantArgType.TEXT_PACKAGE_NAME)
        .withSingleValueDescriber<String> {
            R.string.format_notification_owner.format(it.foreColored())
        }

    @AppletOrdinal(0x0001)
    val notificationTitleIs = appletOption(R.string.notification_title_is) {
        NotificationTextCriterion(matchContent = false)
    }.withValueArgument<String>(R.string.notification_title)
        .withSingleValueDescriber<String> {
            R.string.format_notification_title_is.format(it.foreColored())
        }

    @AppletOrdinal(0x0002)
    val notificationContentIs = appletOption(R.string.notification_content_is) {
        NotificationTextCriterion(matchContent = true)
    }.withValueArgument<String>(R.string.notification_content)
        .withSingleValueDescriber<String> {
            R.string.format_notification_content_is.format(it.foreColored())
        }
}