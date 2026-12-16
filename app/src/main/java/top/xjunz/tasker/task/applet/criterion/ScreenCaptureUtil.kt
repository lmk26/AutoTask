/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.annotation.RequiresApi
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.shared.trace.TraceFileLog.logTrace
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.service.ProjectionCaptureService
import top.xjunz.tasker.service.controller.ShizukuAutomatorServiceController
import top.xjunz.tasker.service.uiAutomation

/**
 * Captures the current screen.
 *
 * - Accessibility mode: the UiAutomation lives in the app process, so the
 *   screenshot is taken locally.
 * - Shizuku mode (rule execution): falls back to the remote UiAutomation
 *   binder. For template editing, use [prepareProjectionForEditing]
 *   followed by MediaProjection with an auto-approved token.
 *
 * @author xjunz 2024/02/01
 */
object ScreenCaptureUtil {

    /**
     * Result of a capture attempt.
     */
    class CaptureResult(
        val bitmap: Bitmap?,
        val error: String?
    ) {
        val isOk: Boolean get() = bitmap != null
    }

    /**
     * Prepared projection state for editing-time capture.
     */
    class ProjectionPrepared(
        val captureIntent: Intent?,
        val error: String?
    ) {
        val isOk: Boolean get() = captureIntent != null
    }

    /**
     * Grants the projection appop and prepares the capture intent for the
     * template editor. Caller must launch [ProjectionPrepared.captureIntent]
     * and pass the result to
     * [MediaProjectionScreenshot.captureScreenWithToken].
     */
    fun prepareProjectionForEditing(): ProjectionPrepared {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return ProjectionPrepared(null, "此设备不支持 MediaProjection 截图")
        }
        if (!MediaProjectionScreenshot.grantProjectionPermission()) {
            return ProjectionPrepared(null, "Shizuku 授权截图权限失败")
        }
        val intent = MediaProjectionScreenshot.createCaptureIntent()
        TraceFileLog.log("ScreenCapture: projection intent ready")
        return ProjectionPrepared(intent, null)
    }

    /**
     * Captures the screen during rule execution (no dialog allowed).
     *
     * Priority: accessibility UiAutomation (app process) -> projection
     * cached frame -> remote UiAutomation binder. Does NOT read
     * [OperatingMode]/Preferences because the privileged (Shizuku) process
     * cannot initialize those classes.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    fun captureFullScreen(): CaptureResult {
        // The current process's UiAutomation (app or privileged) can take
        // a screenshot directly; try it first in either process.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val local = captureLocally()
            if (local.isOk) return local
            TraceFileLog.log("ScreenCapture: uiAutomation failed (${local.error}), trying projection")
        }
        val proj = captureViaProjection()
        if (proj.isOk) return proj
        TraceFileLog.log("ScreenCapture: projection unavailable (${proj.error}), trying remote")
        return captureViaRemote()
    }

    private fun captureLocally(): CaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val msg = "local capture requires API 30+, current=${Build.VERSION.SDK_INT}"
            TraceFileLog.log("ScreenCapture: $msg")
            return CaptureResult(null, "截图失败：$msg")
        }
        return runCatching {
            val bitmap = uiAutomation.takeScreenshot()
            logcat("ScreenCapture: ok ${bitmap.width}x${bitmap.height}")
            TraceFileLog.log("ScreenCapture: local ok ${bitmap.width}x${bitmap.height}")
            CaptureResult(bitmap, null)
        }.onFailure {
            logcat("ScreenCapture: failed - ${it.message}")
            TraceFileLog.log("ScreenCapture: local failed - ${it.message}")
            it.logTrace()
        }.getOrElse {
            CaptureResult(null, "截图失败：${it.message}")
        }
    }

    private fun captureViaProjection(): CaptureResult {
        if (ProjectionCaptureService.isCapturing()) {
            val frame = ProjectionCaptureService.getLatestFrame()
            if (frame != null) {
                TraceFileLog.log("ScreenCapture: captured via projection frame")
                return CaptureResult(frame, null)
            }
            return CaptureResult(null, "投影服务无可用帧")
        }
        return CaptureResult(null, "投影服务未运行")
    }

    private fun captureViaRemote(): CaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return CaptureResult(null, "截图失败：远程截图需要 API 30+")
        }
        return runCatching {
            val remote = ShizukuAutomatorServiceController.remoteService
            if (remote == null) {
                TraceFileLog.log("ScreenCapture: remoteService is null")
                return CaptureResult(null, "Shizuku 服务未连接")
            }
            TraceFileLog.log("ScreenCapture: remote binder=${remote.asBinder()}")
            val bytes = remote.takeScreenshot()
            TraceFileLog.log("ScreenCapture: remote returned ${bytes.size} bytes")
            if (bytes.isEmpty()) {
                return CaptureResult(null, "截图失败：服务返回空数据")
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return CaptureResult(null, "截图失败：无法解码")
            logcat("ScreenCapture: ok ${bitmap.width}x${bitmap.height}")
            TraceFileLog.log("ScreenCapture: remote ok ${bitmap.width}x${bitmap.height}")
            CaptureResult(bitmap, null)
        }.onFailure {
            logcat("ScreenCapture: failed - ${it.message}")
            TraceFileLog.log("ScreenCapture: remote failed - ${it.message}")
            it.logTrace()
        }.getOrElse {
            CaptureResult(null, "截图失败：${it.message}")
        }
    }
}