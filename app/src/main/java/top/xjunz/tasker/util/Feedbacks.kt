/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.util

import android.content.Context
import android.net.Uri
import android.os.Build
import rikka.shizuku.Shizuku
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.api.UPDATE_REPO_NAME
import top.xjunz.tasker.api.UPDATE_REPO_OWNER
import top.xjunz.tasker.app
import top.xjunz.tasker.ktx.viewUrlSafely
import top.xjunz.tasker.service.remoteAutomatorService

/**
 * @author xjunz 2023/03/06
 */
object Feedbacks {

    // 本项目 GitHub Issues 地址
    const val ISSUES_URL = "https://github.com/$UPDATE_REPO_OWNER/$UPDATE_REPO_NAME/issues"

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

    // 跳转到本项目 GitHub Issues 页面
    fun openIssues(context: Context = app) {
        context.viewUrlSafely(ISSUES_URL)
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
            try {
                remoteAutomatorService
                    ?.getPrivilegedTraceLog()?.let {
                        if (it.isNotEmpty()) {
                            sb.appendLine("===== Privileged priv_trace.log =====")
                            sb.append(it.toString(Charsets.UTF_8))
                        }
                    }
            } catch (_: Throwable) {}
            val dir = java.io.File(app.cacheDir, "share")
            dir.mkdirs()
            val export = java.io.File(dir, "log_export.txt")
            export.writeText(sb.toString())
            androidx.core.content.FileProvider.getUriForFile(
                app, "${app.packageName}.provider.file", export
            )
        }.getOrNull()
    }
}