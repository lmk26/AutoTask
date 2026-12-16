/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.util

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import rikka.shizuku.Shizuku
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.launchIntentSafely
import top.xjunz.tasker.ktx.viewUrlSafely

/**
 * @author xjunz 2023/03/06
 */
object Feedbacks {

    fun dumpEnvInfo() = buildString {
        appendLine("Basic:")
        appendLine("--version code = ${BuildConfig.VERSION_CODE}")
        appendLine("--version name = ${BuildConfig.VERSION_NAME}")
        appendLine("--android version = ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})")
        appendLine("--brand & model = ${Build.BRAND} ${Build.MODEL}")
        appendLine("--supported abi = ${Build.SUPPORTED_ABIS.joinToString()}")

        appendLine("Shizuku:")
        val shizukuBinderReceived = Shizuku.pingBinder()
        appendLine("--ping binder = $shizukuBinderReceived")
        if (shizukuBinderReceived) {
            appendLine("--shizuku version = ${Shizuku.getVersion()}")
            appendLine("--uid = ${Shizuku.getUid()}")
        }
    }

        fun addGroup() {
        app.viewUrlSafely("mqqapi://card/show_pslcard?src_type=internal&version=1&uin=258644994&card_type=group&source=qrcode")
    }

    /**
     * Merges the app-process trace (external files dir) and the privileged
     * task trace (fetched over the Shizuku binder) into one file and
     * returns its FileProvider URI, ready to attach to a feedback email.
     */
    fun buildLogAttachmentUri(): Uri? {
        return runCatching {
            val sb = StringBuilder()
            val mainLog = java.io.File(app.getExternalFilesDir(""), "trace.log")
            if (mainLog.exists()) {
                sb.appendLine("===== App process trace.log =====")
                sb.append(mainLog.readText())
            }
            runCatching {
                top.xjunz.tasker.service.controller.ShizukuAutomatorServiceController.remoteService
                    ?.getPrivilegedTraceLog()?.let {
                        if (it.isNotEmpty()) {
                            sb.appendLine("===== Privileged priv_trace.log =====")
                            sb.append(it.toString(Charsets.UTF_8))
                        }
                    }
            }
            val dir = java.io.File(app.cacheDir, "share")
            dir.mkdirs()
            val export = java.io.File(dir, "log_export.txt")
            export.writeText(sb.toString())
            androidx.core.content.FileProvider.getUriForFile(
                app, "${app.packageName}.provider.file", export
            )
        }.getOrNull()
    }

    fun feedbackByEmail(file: Uri?) {
        val subject = R.string.mail_subject.format(formatCurrentTime())
        val body = R.string.mail_body.format(dumpEnvInfo())
        if (file != null) {
            // Attachments need ACTION_SEND (SENDTO drops EXTRA_STREAM).
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, body)
                putExtra(Intent.EXTRA_STREAM, file)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            app.launchIntentSafely(intent)
            return
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(
            Intent.EXTRA_SUBJECT, subject
        ).putExtra(Intent.EXTRA_TEXT, body)
        app.launchIntentSafely(intent)
    }

    fun feedbackErrorByEmail(error: String) {
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).putExtra(
            Intent.EXTRA_SUBJECT, R.string.mail_subject.format(formatCurrentTime())
        ).putExtra(Intent.EXTRA_TEXT, R.string.mail_body.format(dumpEnvInfo() + "\n" + error))
        app.launchIntentSafely(intent)
    }
}