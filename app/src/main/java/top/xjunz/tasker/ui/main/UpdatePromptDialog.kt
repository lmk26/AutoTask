/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.content.Context
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.api.UpdateInfo
import top.xjunz.tasker.ktx.toast

/**
 * The two "there is a newer release" prompts, built from a single code path.
 *
 * Why an object here instead of a `BaseDialogFragment` subclass: the prompt the
 * app has always shown for an update is not the `dialog_version_info.xml`
 * fragment (that one is the *版本信息* card with its own "检查更新" button) but a
 * [MaterialAlertDialogBuilder] created inline in `MainActivity`. Building the
 * beta prompt from the very same builder - same title+message construction, same
 * dismiss handling, same positive-button download branch, only one extra button
 * - is what makes "外观与正常更新界面相像" true *by construction* instead of by a
 * hand-copied layout that can drift. A separate fragment with a duplicated
 * layout would have to re-derive the HTML changelog rendering, the material
 * dialog theme and the download branch, i.e. three opportunities to differ.
 *
 * [showBeta] is only reachable for a `-beta` release; whether the prompt appears
 * at all is decided by [top.xjunz.tasker.api.decideUpdatePrompt].
 */
object UpdatePromptDialog {

    /**
     * The APK to download for [info]: the in-app direct asset first (the
     * ABI-matched one already picked by `GitHubRelease.pickApkAsset`), then the
     * release page fallbacks.
     *
     * Shared by both prompts so the beta "更新" button provably takes the same
     * download branch as the normal one.
     */
    fun resolveDownloadUrl(info: UpdateInfo): String {
        return info.direct_install_url.ifBlank {
            info.update_url.ifBlank { info.installUrl }
        }
    }

    /**
     * The prompt for a newer *stable* release: 「取消」/「下载」.
     *
     * This is the app's long-standing update prompt, unchanged except that it
     * now goes through [resolveDownloadUrl] like the beta one.
     */
    fun showNormal(
        context: Context,
        info: UpdateInfo,
        onDismiss: () -> Unit,
        onUpdate: (url: String) -> Unit
    ): AlertDialog {
        return prompt(context, R.string.has_updates, info)
            .setOnDismissListener { onDismiss() }
            .setOnCancelListener { onDismiss() }
            .setPositiveButton(R.string.download) { _, _ -> onUpdate(resolveDownloadUrl(info)) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * The prompt for a newer `-beta` release: 「取消」/「下载」/「不再提醒」.
     *
     * The positive button says 下载 - the same label as [showNormal] - because
     * the app has never been able to update itself: both paths only fetch the
     * APK and then hand it to the system installer. Calling one of them 更新
     * would promise an in-app upgrade that does not exist.
     *
     * 「不再提醒」 flips [Preferences.suppressBetaUpdates] and closes the prompt.
     * That flag only mutes *betas*: it is consulted by
     * [top.xjunz.tasker.api.decideUpdatePrompt], whose stable-release branch runs
     * before the flag is ever read, so a following stable release is still
     * announced. The same flag is exposed as a switch in [VersionInfoDialog], so
     * the choice can be taken back at any time.
     */
    fun showBeta(
        context: Context,
        info: UpdateInfo,
        onDismiss: () -> Unit,
        onUpdate: (url: String) -> Unit
    ): AlertDialog {
        return prompt(context, R.string.has_beta_updates, info)
            .setOnDismissListener { onDismiss() }
            .setOnCancelListener { onDismiss() }
            .setPositiveButton(R.string.download) { _, _ -> onUpdate(resolveDownloadUrl(info)) }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.dont_remind_beta) { _, _ ->
                Preferences.suppressBetaUpdates = true
            }
            .show()
    }

    /**
     * The part both prompts share verbatim: the same material dialog, the same
     * translated title slot and the same rendered release notes.
     */
    private fun prompt(
        context: Context,
        @StringRes title: Int,
        info: UpdateInfo
    ): MaterialAlertDialogBuilder {
        return MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage(info.formatToString())
    }
}

/**
 * Small helper that keeps the "更新" branch identical for both prompts: the
 * caller passes the downloader in, an empty URL surfaces the same 「失败」 toast
 * the stable prompt has always shown.
 */
fun updateWithFallbackToast(url: String, download: (String) -> Unit) {
    if (url.isBlank()) {
        toast(R.string.failed)
    } else {
        download(url)
    }
}
