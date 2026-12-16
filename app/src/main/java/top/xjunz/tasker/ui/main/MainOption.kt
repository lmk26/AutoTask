/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.api.ai.AiConversationStore
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.autostart.AutoStartUtil
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboardMode
import top.xjunz.tasker.service.isPremium
import top.xjunz.tasker.upForGrabs

/**
 * @author xjunz 2023/02/27
 */
sealed class MainOption(
    @StringRes val title: Int,
    @DrawableRes val icon: Int,
    var desc: () -> Any? = { null },
    @StringRes var longDesc: Int = -1
) {
    object PremiumStatus : MainOption(R.string.premium_status, R.drawable.ic_verified_24px, desc = {
        if (isPremium) {
            R.string.activated
        } else {
            R.string.not_activated
        }
    })

    object ExportTasks :
        MainOption(R.string.export_all_tasks, R.drawable.baseline_backup_24)

    object AutoStart :
        MainOption(R.string.auto_start_after_boot, R.drawable.baseline_restart_alt_24, desc = {
            if (AutoStartUtil.isAutoStartEnabled) {
                R.string.is_enabled
            } else {
                R.string.not_is_enabled
            }
        }, R.string.desc_auto_start)

    object WakeLock :
        MainOption(
            R.string.wake_lock,
            R.drawable.ic_outline_lock_24,
            desc = {
                if (Preferences.enableWakeLock) {
                    R.string.enabled
                } else {
                    R.string.not_is_enabled
                }
            },
            longDesc = R.string.tip_wake_lock
        )

    object DebugLog :
        MainOption(
            R.string.debug_log,
            R.drawable.ic_baseline_bug_report_24,
            desc = {
                if (Preferences.enableDebugLog) {
                    R.string.enabled
                } else {
                    R.string.not_is_enabled
                }
            },
            longDesc = R.string.tip_debug_log
        )

    object ExportDebugLog : MainOption(
        R.string.export_debug_log,
        R.drawable.ic_outline_share_24,
        desc = { null },
        longDesc = R.string.tip_export_debug_log
    )

    /**
     * Rolling window of trace.log: 3h (default) or 6h. Mirrors [RuleCopyMode]'s wiring —
     * a popup menu of radio choices, with the current window shown as the desc.
     */
    object DebugLogRetention : MainOption(
        R.string.debug_log_retention,
        R.drawable.ic_baseline_bug_report_24,
        desc = {
            top.xjunz.tasker.app.getString(
                R.string.debug_log_retention_hours,
                top.xjunz.shared.trace.TraceFileLog.normalizedRetention(
                    Preferences.debugLogRetentionHours
                )
            )
        },
        longDesc = R.string.tip_debug_log_retention
    )

    /**
     * How long a shell command may run before it is judged as timed out and the process is
     * killed. Mirrors [DebugLogRetention]'s wiring — a popup menu of radio choices, with the
     * current timeout shown as the desc.
     *
     * The action itself only runs in the privileged process, which cannot read the shared
     * preferences; the value is pushed over the privileged AIDL bridge from
     * [AboutFragment] and cached in [top.xjunz.tasker.task.applet.action.ShellCommandTimeout].
     */
    object ShellCommandTimeout : MainOption(
        R.string.shell_command_timeout,
        R.drawable.baseline_hourglass_empty_24,
        desc = {
            app.getString(
                R.string.shell_command_timeout_desc,
                (Preferences.shellCommandTimeoutMillis / 1000).toInt()
            )
        },
        longDesc = R.string.tip_shell_command_timeout
    )

    object HideFromRecents : MainOption(
        R.string.hide_from_recents,
        R.drawable.ic_outline_lock_24,
        desc = {
            if (Preferences.hideFromRecents) R.string.enabled else R.string.not_is_enabled
        },
        longDesc = R.string.tip_hide_from_recents
    )

    /**
     * Where a copied rule is kept: in-app memory (default) or the system clipboard (shareable to
     * another device). Mirrors [HideFromRecents]'s wiring style.
     */
    object RuleCopyMode : MainOption(
        R.string.rule_copy_mode,
        R.drawable.ic_content_copy_24px,
        desc = {
            when (RuleClipboardMode.fromValue(Preferences.ruleCopyMode)) {
                RuleClipboardMode.CLIPBOARD -> R.string.rule_copy_mode_clipboard
                else -> R.string.rule_copy_mode_in_app
            }
        },
        longDesc = R.string.tip_rule_copy_mode
    )

    /**
     * How the editor's "测试规则" action behaves: really execute the selection (default) or only
     * run the static inspector. Mirrors [RuleCopyMode]'s wiring.
     *
     * The enum is referenced through its package because this object's name shadows it here.
     */
    object RuleTestMode : MainOption(
        R.string.rule_test_mode,
        R.drawable.ic_baseline_play_arrow_24,
        desc = {
            when (top.xjunz.tasker.engine.applet.clipboard.RuleTestMode.fromValue(
                Preferences.ruleTestMode
            )) {
                top.xjunz.tasker.engine.applet.clipboard.RuleTestMode.STATIC ->
                    R.string.rule_test_mode_static

                else -> R.string.rule_test_mode_execute
            }
        },
        longDesc = R.string.tip_rule_test_mode
    )

    object NightMode : MainOption(R.string.night_mode, R.drawable.baseline_nights_stay_24, desc = {
        when (Preferences.nightMode) {
            AppCompatDelegate.MODE_NIGHT_YES -> R.string.turn_on
            AppCompatDelegate.MODE_NIGHT_NO -> R.string.turn_off
            else -> R.string.follow_system
        }
    })


    object AiConfig : MainOption(
        R.string.ai_config,
        R.drawable.ic_baseline_auto_awesome_24,
        desc = {
            if (Preferences.aiApiKey.isNullOrBlank()) R.string.ai_not_configured_desc
            else R.string.ai_configured_desc
        },
        longDesc = R.string.ai_config_desc
    )

    object AiHistory : MainOption(
        R.string.ai_history,
        R.drawable.baseline_chat_24,
        desc = {
            val n = AiConversationStore.all().size
            if (n == 0) R.string.ai_history_empty_desc else app.getString(R.string.ai_history_count, n)
        },
        longDesc = R.string.ai_history_desc
    )

    object BackupPolicy : MainOption(
        R.string.backup_policy,
        R.drawable.baseline_backup_24,
        desc = {
            when (Preferences.taskBackupPolicy) {
                top.xjunz.tasker.task.storage.BackupPolicy.NEVER -> R.string.backup_never
                top.xjunz.tasker.task.storage.BackupPolicy.ALWAYS -> R.string.backup_always
                else -> R.string.backup_ai_only
            }
        },
        longDesc = R.string.backup_policy_desc
    )

    object Feedback : MainOption(R.string.feedback_and_communicate, R.drawable.baseline_chat_24)

    object VersionInfo : MainOption(R.string.version_info, R.drawable.baseline_info_24, desc = {
        if (app.updateInfo.value?.hasUpdates() == true) {
            R.string.new_version_detected
        } else {
            BuildConfig.VERSION_NAME
        }
    })

    object About : MainOption(
        R.string.about,
        R.drawable.ic_baseline_more_vert_24,
        longDesc = R.string.more_to_say
    )

    object BubbleSize : MainOption(
        R.string.bubble_size,
        R.drawable.ic_tune_24px,
        desc = { null },
        longDesc = R.string.bubble_size_desc
    )

    object BubbleSettings : MainOption(
        R.string.bubble_settings_title,
        R.drawable.ic_tune_24px,
        desc = { null },
        longDesc = -1
    )

    companion object {
        val ALL_OPTIONS = if (upForGrabs) {
            arrayOf(
                BubbleSettings, AiConfig, AiHistory, BackupPolicy, ExportTasks, AutoStart,
                WakeLock, DebugLog, ExportDebugLog, DebugLogRetention, ShellCommandTimeout,
                HideFromRecents, RuleCopyMode, RuleTestMode, NightMode, Feedback, VersionInfo,
                About
            )
        } else {
            arrayOf(
                PremiumStatus, BubbleSettings, AiConfig, AiHistory, BackupPolicy, ExportTasks,
                AutoStart, WakeLock, DebugLog, ExportDebugLog, DebugLogRetention,
                ShellCommandTimeout, HideFromRecents, RuleCopyMode, RuleTestMode, NightMode,
                Feedback, VersionInfo, About
            )
        }
    }
}