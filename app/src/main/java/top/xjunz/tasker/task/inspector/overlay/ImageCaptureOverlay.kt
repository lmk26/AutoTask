/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.inspector.overlay

import android.graphics.Bitmap
import android.view.WindowManager
import androidx.core.view.isVisible
import top.xjunz.tasker.databinding.OverlayImageCaptureBinding
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.observe
import top.xjunz.tasker.service.ProjectionCaptureService
import top.xjunz.tasker.service.a11yAutomatorService
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.task.inspector.FloatingInspector
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.ui.main.EventCenter
import top.xjunz.tasker.ui.main.EventCenter.doOnEventReceived

/**
 * Screen capture selector inside the floating inspector. It stays hidden
 * until the user taps "start capture" in the expanded bubble toolbar; then
 * the inspector chrome collapses, the current screen is captured, and a
 * resizable selection box is shown. On confirm the chosen region is
 * delivered as the template via the template editor's static callback.
 *
 * @author xjunz 2024/02/01
 */
class ImageCaptureOverlay(inspector: FloatingInspector) :
    FloatingInspectorOverlay<OverlayImageCaptureBinding>(inspector) {

    companion object {
        const val EVENT_REQUEST_CAPTURE = "inspector.event.REQUEST_CAPTURE"

        private const val TAG = "ImageCaptureOverlay"
    }

    override fun modifyLayoutParams(base: WindowManager.LayoutParams) {
        super.modifyLayoutParams(base)
        // Cover the ENTIRE screen including the status bar / cutout: the
        // screenshot bitmap is full-screen (1080x2414 with status bar), so
        // the selection view must be laid out over the same area. Without
        // these flags the accessibility overlay only spans the content
        // region, fitCenter adds a letterbox, and selectionRect/scale maps
        // to the wrong bitmap coordinates (template cropped off-target ->
        // runtime match finds nothing).
        base.width = WindowManager.LayoutParams.MATCH_PARENT
        base.height = WindowManager.LayoutParams.MATCH_PARENT
        base.flags = base.flags or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            base.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private var currentFrame: Bitmap? = null

    override fun onOverlayInflated() {
        super.onOverlayInflated()
        // The overlay only becomes visible after the user requests a
        // capture from the expanded bubble toolbar.
        rootView.isVisible = false
        binding.btnCancel.setOnClickListener { cancelCapture() }
        binding.btnConfirm.setOnClickListener { confirmSelection() }
        // Directional nudge: tap steps once, long-press repeats.
        binding.btnNudgeLeft.setOnClickListener { binding.rsvSelection.nudge(left = true) }
        binding.btnNudgeRight.setOnClickListener { binding.rsvSelection.nudge(right = true) }
        binding.btnNudgeUp.setOnClickListener { binding.rsvSelection.nudge(up = true) }
        binding.btnNudgeDown.setOnClickListener { binding.rsvSelection.nudge(down = true) }
        binding.btnNudgeLeft.setOnLongClickListener { repeatNudge { it.nudge(left = true) } }
        binding.btnNudgeRight.setOnLongClickListener { repeatNudge { it.nudge(right = true) } }
        binding.btnNudgeUp.setOnLongClickListener { repeatNudge { it.nudge(up = true) } }
        binding.btnNudgeDown.setOnLongClickListener { repeatNudge { it.nudge(down = true) } }
        // Handle the capture request dispatched by the toolbar button.
        inspector.doOnEventReceived<Unit>(EVENT_REQUEST_CAPTURE) {
            TraceFileLog.log("$TAG: capture requested")
            startCapture()
        }
    }

    /**
     * Repeats a nudge action while the button is held.
     */
    private fun repeatNudge(block: (top.xjunz.tasker.ui.widget.RectSelectionView) -> Unit): Boolean {
        binding.rsvSelection.post(object : Runnable {
            override fun run() {
                block(binding.rsvSelection)
                if (binding.rsvSelection.isPressed) {
                    binding.rsvSelection.postDelayed(this, 60)
                }
            }
        })
        return true
    }

    /**
     * Starts the capture: collapse the bubble chrome, hide ourselves, take
     * the screenshot and then show the selection UI.
     */
    private fun startCapture() {
        TraceFileLog.log("$TAG: startCapture")
        vm.isCollapsed.value = true
        vm.isCaptureSelecting.value = true
        rootView.isVisible = false
        // Wait for the bubble toolbar's collapse animation to finish before
        // capturing; otherwise its fading-out icon is frozen into the frame
        // (a residual overlay that also pollutes the template) and the
        // selection box appears on top of it. 200ms was too short on the
        // test device, leaving a visible toolbar ghost in the screenshot.
        rootView.postDelayed({
            captureScreen()
        }, 500)
    }

    private fun captureScreen() {
        val bitmap = runCatching {
            captureForTemplate()
        }.onFailure {
            TraceFileLog.log("$TAG: capture failed - ${it.message}")
        }.getOrNull()
        if (bitmap == null) {
            TraceFileLog.log("$TAG: no bitmap")
             vm.makeToast(R.string.screenshot_failed)
            cancelCapture()
            return
        }
        currentFrame = bitmap
        rootView.isVisible = true
        binding.llMaskHint.isVisible = false
        binding.ivScreenshot.setImageBitmap(bitmap)
        binding.ivScreenshot.isVisible = true
        binding.rsvSelection.isVisible = true
        positionActionsBar()
        binding.llActions.isVisible = true
    }

    /**
     * Places the action bar adjacent to the selection box: below it when
     * there is room, otherwise above it. This keeps the bar off the
     * captured screenshot area when the user confirms.
     */
    private fun positionActionsBar() {
        val lp = binding.llActions.layoutParams as android.widget.FrameLayout.LayoutParams
        val rect = binding.rsvSelection.selectionRect
        val overlayHeight = rootView.height.toFloat()
        val boxCenterY = (rect.top + rect.bottom) / 2f
        // If the selection is in the upper half, there is more room below
        // the box, so dock the bar to the bottom; otherwise top.
        lp.gravity = if (boxCenterY < overlayHeight / 2f) {
            android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
        } else {
            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
        }
        binding.llActions.layoutParams = lp
    }

    private fun a11yServiceRunning(): Boolean {
        return runCatching { a11yAutomatorService.isRunning }.getOrDefault(false)
    }

    private fun captureViaProjection(): Bitmap? {
        // The projection service is started by the template editor before
        // showing the floating inspector; poll for the first frame.
        if (!ProjectionCaptureService.isCapturing()) {
            TraceFileLog.log("$TAG: projection service not running")
            return null
        }
        for (i in 0 until 30) {
            val frame = ProjectionCaptureService.getLatestFrame()
            if (frame != null) {
                TraceFileLog.log("$TAG: projection frame ${frame.width}x${frame.height}")
                // The service returns an owned copy; safe to use directly.
                return frame
            }
            Thread.sleep(100)
        }
        TraceFileLog.log("$TAG: projection frame timeout")
        return null
    }

    /**
     * Captures the frame used to select the template. Prefers the same
     * UiAutomation screenshot the runtime matcher uses, so the template's
     * pixel coordinates match the runtime screenshot exactly (click-assistant
     * uses one MediaProjection source for both; we mirror that by using one
     * UiAutomation source for both). Falls back to the projection frame when
     * the accessibility service is not available.
     */
    private fun captureForTemplate(): Bitmap? {
        if (a11yServiceRunning()) {
            val shot = runCatching { uiAutomation.takeScreenshot() }.getOrNull()
            if (shot != null) {
                TraceFileLog.log("$TAG: uiAutomation frame ${shot.width}x${shot.height}")
                return shot
            }
            TraceFileLog.log("$TAG: uiAutomation screenshot failed, falling back to projection")
        }
        return captureViaProjection()
    }

    private fun confirmSelection() {
        val src = currentFrame ?: run {
            TraceFileLog.log("$TAG: confirm without frame")
            return
        }
        rootView.post { doConfirm(src) }
    }

    private fun doConfirm(src: Bitmap) {
        val viewWidth = rootView.width
        val viewHeight = rootView.height
        if (viewWidth <= 0 || viewHeight <= 0) {
            TraceFileLog.log("$TAG: overlay not measured ${viewWidth}x$viewHeight")
             vm.makeToast(R.string.screenshot_failed)
            cancelCapture()
            return
        }
        // fitCenter scale of the screenshot inside the view.
        val scale = minOf(
            viewWidth.toFloat() / src.width,
            viewHeight.toFloat() / src.height
        )
        val rawSelection = binding.rsvSelection.selectionRect
        // The overlay window spans the full screen (FLAG_LAYOUT_IN_SCREEN +
        // FLAG_LAYOUT_NO_LIMITS), so the selection view's local coordinates
        // are already screen coordinates; no window offset is needed. The
        // fitCenter letterbox is undone inside toBitmapRect.
        TraceFileLog.log(
            "$TAG: confirm src=${src.width}x${src.height} view=${viewWidth}x$viewHeight " +
                "scale=$scale sel=$rawSelection"
        )
        val rect = binding.rsvSelection.toBitmapRect(
            src.width, src.height, scale, viewWidth, viewHeight
        )
        if (rect == null) {
            TraceFileLog.log("$TAG: invalid selection ${binding.rsvSelection.selectionRect}")
             vm.makeToast(R.string.pls_select_region)
            return
        }
        TraceFileLog.log("$TAG: bitmap rect=$rect")
        val cropped = runCatching {
            Bitmap.createBitmap(src, rect.left, rect.top, rect.width(), rect.height())
        }.onFailure {
            TraceFileLog.log("$TAG: crop failed - ${it.message}")
        }.getOrNull()
        if (cropped == null) {
             vm.makeToast(R.string.screenshot_failed)
            cancelCapture()
            return
        }
        TraceFileLog.log("$TAG: cropped ${cropped.width}x${cropped.height}")
         vm.makeToast(R.string.template_image_updated)
        top.xjunz.tasker.ui.task.editor.ImageTemplateEditorDialog.deliverTemplate(cropped, rect)
        closeSelectionBox()
        returnToApp()
    }

    /**
     * After the template is confirmed the user must come back to AutoTask
     * to keep configuring (similarity/delay/OK). The inspector floats over
     * another app, so close it and bring the tasker UI to the front.
     */
    private fun returnToApp() {
        try {
            a11yAutomatorService.destroyFloatingInspector()
        } catch (_: Throwable) {}
        try {
            val intent = top.xjunz.tasker.app.packageManager
                .getLaunchIntentForPackage(top.xjunz.tasker.app.packageName)?.apply {
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                }
            top.xjunz.tasker.app.startActivity(intent)
        } catch (_: Throwable) {}
    }

    private fun cancelCapture() {
        TraceFileLog.log("$TAG: cancelCapture")
        closeSelectionBox()
    }

    /**
     * Closes the selection UI: hides the screenshot/selection views and
     * restores the bubble. The inspector stays alive so the user can
     * capture again.
     */
    private fun closeSelectionBox() {
        currentFrame?.recycle()
        currentFrame = null
        rootView.isVisible = false
        binding.ivScreenshot.isVisible = false
        binding.rsvSelection.isVisible = false
        binding.llActions.isVisible = false
        vm.isCaptureSelecting.value = false
        vm.isCollapsed.value = true
        // The capture is done (confirmed or cancelled): stop the foreground
        // projection service so its "正在截取屏幕…" notification disappears
        // instead of lingering in the notification bar.
        try {
            top.xjunz.tasker.service.ProjectionCaptureService.stopCapture(top.xjunz.tasker.app)
        } catch (_: Throwable) {}
    }
}