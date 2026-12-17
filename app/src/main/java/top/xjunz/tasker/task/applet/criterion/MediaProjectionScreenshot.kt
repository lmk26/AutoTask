/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.topjohnwu.superuser.Shell
import rikka.shizuku.Shizuku
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.app
import top.xjunz.tasker.service.OperatingMode
import top.xjunz.tasker.service.ProjectionCaptureService
import java.lang.reflect.Method

/**
 * Sets up the MediaProjection screen capture pipeline. The PROJECT_MEDIA
 * appop is granted through Shizuku so the permission dialog is
 * auto-approved; the token is then handed to the foreground
 * [ProjectionCaptureService] which keeps a latest frame cache.
 *
 * @author xjunz 2024/02/01
 */
@RequiresApi(Build.VERSION_CODES.O)
object MediaProjectionScreenshot {

    private const val TAG = "MediaProjectionScreenshot"

    /**
     * Grants the PROJECT_MEDIA appop through Shizuku so that the
     * screen-capture permission dialog is auto-approved.
     */
    fun grantProjectionPermission(): Boolean {
        return try {
            val packageName = app.packageName
            val command = "appops set $packageName PROJECT_MEDIA allow"
            if (OperatingMode.CURRENT == OperatingMode.Root) {
                TraceFileLog.log("$TAG: grant via root -> $command")
                val res = Shell.cmd(command).exec()
                TraceFileLog.log("$TAG: root appops code=${res.code} out=${res.out}")
                return res.isSuccess
            }
            TraceFileLog.log("$TAG: grant via shizuku -> $command")
            val process = createShizukuProcess(arrayOf("sh", "-c", command))
                ?: return false
            val exit = process.waitFor()
            val output = process.inputStream.bufferedReader().readText()
            TraceFileLog.log("$TAG: appops exit=$exit output=$output")
            exit == 0
        } catch (t: Throwable) {
            TraceFileLog.log("$TAG: grant failed - ${t.message}")
            false
        }
    }

    /**
     * Creates the screen-capture permission intent. Because the appop is
     * already allowed, the resulting dialog is auto-approved.
     */
    fun createCaptureIntent(): Intent {
        val pm = app.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        return pm.createScreenCaptureIntent()
    }

    /**
     * Binds the granted token and starts the foreground capture service.
     * Returns true when the service pipeline is up.
     */
    fun startCaptureService(resultCode: Int, data: Intent): Boolean {
        if (resultCode != Activity.RESULT_OK || data == null) {
            TraceFileLog.log("$TAG: invalid result resultCode=$resultCode")
            return false
        }
        ProjectionCaptureService.startCapture(app, data)
        TraceFileLog.log("$TAG: capture service started")
        return true
    }

    /**
     * Creates a process with shell privileges through Shizuku via
     * reflection on the private [Shizuku.newProcess] method.
     */
    private fun createShizukuProcess(args: Array<String>): Process? {
        return try {
            val method: Method = Shizuku::class.java.getDeclaredMethod(
                "newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java
            )
            method.isAccessible = true
            method.invoke(null, args, null, null) as? Process
        } catch (t: Throwable) {
            TraceFileLog.log("$TAG: newProcess reflect failed - ${t.message}")
            null
        }
    }
}