/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Base64
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogImageTemplateEditorBinding
import top.xjunz.tasker.ktx.doWhenCreated
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.service.ProjectionCaptureService
import top.xjunz.tasker.task.applet.criterion.A11yAutoEnabler
import top.xjunz.tasker.task.applet.criterion.MediaProjectionScreenshot
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.task.inspector.overlay.ImageCaptureOverlay
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.ui.main.EventCenter.doOnEventReceived
import top.xjunz.tasker.ui.task.inspector.FloatingInspectorDialog
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener

/**
 * Argument editor for the image criterion. Shows the captured template
 * image and a button to capture a new one from the screen through the
 * floating inspector, exactly like other criteria's argument editors.
 *
 * @author xjunz 2024/02/01
 */
class ImageTemplateEditorDialog : BaseDialogFragment<DialogImageTemplateEditorBinding>() {

    override val isFullScreen: Boolean = false

    private class InnerViewModel : ViewModel() {
        var templateBase64: String? = null
        var similarity: Int = 70
        var searchMode: Int = 0
        var searchRegion: String? = null
        var delayMs: Int = 100
        var timeoutMs: Int = 3000
        lateinit var doOnCompleted: (String, Int, Int, String?, Int, Int) -> Unit
    }

    private val viewModel by viewModels<InnerViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        updatePreview(viewModel.templateBase64)
        binding.sbSimilarity.progress = viewModel.similarity
        binding.tvSimilarity.text = getString(
            R.string.format_similarity_percent, viewModel.similarity
        )
        binding.sbSimilarity.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: android.widget.SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    binding.tvSimilarity.text = getString(
                        R.string.format_similarity_percent, progress
                    )
                }

                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) = Unit
            }
        )
        binding.etDelay.setText(viewModel.delayMs.toString())
        binding.etTimeout.setText(viewModel.timeoutMs.toString())
        binding.btnCapture.setNoDoubleClickListener {
            captureFromScreen()
        }
        binding.btnOk.setNoDoubleClickListener {
            val delay = binding.etDelay.text.toString().toIntOrNull() ?: 100
            val timeout = binding.etTimeout.text.toString().toIntOrNull() ?: 3000
            // Search mode is always 1: match the captured region first,
            // then fall back to the full screen automatically in the matcher.
            viewModel.doOnCompleted(
                viewModel.templateBase64 ?: "",
                binding.sbSimilarity.progress,
                1,
                viewModel.searchRegion,
                delay.coerceIn(0, 10000),
                timeout.coerceIn(0, 60000)
            )
            dismiss()
        }
        binding.btnCancel.setNoDoubleClickListener {
            dismiss()
        }
    }

    private var projectionLauncher: androidx.activity.result.ActivityResultLauncher<android.content.Intent>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        projectionLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            TraceFileLog.log("ImageTemplateEditorDialog: projection result=${result.resultCode}")
            if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
                MediaProjectionScreenshot.startCaptureService(result.resultCode, result.data!!)
                showFloatingInspector()
            } else {
                TraceFileLog.log("ImageTemplateEditorDialog: projection denied")
                toast(R.string.screenshot_failed)
                binding.btnCapture.isEnabled = true
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        templateCallback = null
    }

    private fun captureFromScreen() {
        TraceFileLog.log("ImageTemplateEditorDialog: captureFromScreen clicked, a11y=${A11yAutoEnabler.isA11yRunning()} proj=${ProjectionCaptureService.isCapturing()}")
        binding.btnCapture.isEnabled = false
        Thread {
            // 1. Ensure accessibility (floating inspector needs it)
            if (!A11yAutoEnabler.isA11yRunning()) {
                A11yAutoEnabler.enableViaShizuku()
                A11yAutoEnabler.waitForA11y()
            }
            // 2. Grant the PROJECT_MEDIA appop first so the capture dialog
            // is auto-approved instead of prompting every time.
            val granted = top.xjunz.tasker.task.applet.criterion.MediaProjectionScreenshot
                .grantProjectionPermission()
            TraceFileLog.log("ImageTemplateEditorDialog: grantProjectionPermission=$granted")
            // 3. Ensure the projection service is running on the UI thread.
            requireActivity().runOnUiThread {
                if (ProjectionCaptureService.isCapturing()) {
                    showFloatingInspector()
                } else if (granted) {
                    TraceFileLog.log("ImageTemplateEditorDialog: requesting projection permission")
                    projectionLauncher?.launch(MediaProjectionScreenshot.createCaptureIntent())
                } else {
                    toast(R.string.projection_grant_failed)
                    binding.btnCapture.isEnabled = true
                }
            }
        }.start()
    }

    private fun showFloatingInspector() {
        TraceFileLog.log("ImageTemplateEditorDialog: showing floating inspector")
        binding.btnCapture.isEnabled = true
        FloatingInspectorDialog().setMode(InspectorMode.IMAGE_CAPTURE).show(childFragmentManager)
    }

    private fun onTemplateCaptured(bitmap: Bitmap, region: android.graphics.Rect?) {
        val bytes = java.io.ByteArrayOutputStream().also {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        viewModel.templateBase64 = Base64.encodeToString(bytes, Base64.DEFAULT)
        if (region != null) {
            viewModel.searchMode = 1
            viewModel.searchRegion = "${region.left},${region.top},${region.right},${region.bottom}"
        }
        updatePreview(viewModel.templateBase64)
        toast(R.string.template_image_updated)
    }

    private fun updatePreview(base64: String?) {
        if (base64.isNullOrEmpty()) {
            binding.ivPreview.setImageDrawable(null)
            binding.tvNoImage.isVisible = true
            return
        }
        binding.tvNoImage.isVisible = false
        val bitmap = runCatching {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
        if (bitmap == null) {
            binding.tvNoImage.isVisible = true
            return
        }
        binding.ivPreview.setImageBitmap(bitmap)
    }

    fun init(
        base64: String?,
        similarity: Int,
        searchMode: Int,
        searchRegion: String?,
        delayMs: Int,
        timeoutMs: Int,
        onCompleted: (String, Int, Int, String?, Int, Int) -> Unit
    ) = doWhenCreated {
        viewModel.templateBase64 = base64
        viewModel.similarity = similarity
        viewModel.searchMode = searchMode
        viewModel.searchRegion = searchRegion
        viewModel.delayMs = delayMs
        viewModel.timeoutMs = timeoutMs
        viewModel.doOnCompleted = onCompleted
    }

    companion object {
        /**
         * A static delivery hook set while this editor is open. The
         * floating inspector (which runs over any app) delivers the
         * captured template through here, bypassing LiveData lifecycle
         * restrictions.
         */
        @Volatile
        var templateCallback: ((Bitmap, android.graphics.Rect?) -> Unit)? = null

        /**
         * Shows the editor and delivers the new template base64 on success.
         */
        fun showEditor(
            fm: androidx.fragment.app.FragmentManager,
            host: androidx.fragment.app.Fragment,
            currentBase64: String?,
            currentSimilarity: Int,
            currentSearchMode: Int,
            currentSearchRegion: String?,
            currentDelayMs: Int,
            currentTimeoutMs: Int,
            onCompleted: (String, Int, Int, String?, Int, Int) -> Unit
        ) {
            TraceFileLog.log("ImageTemplateEditorDialog: showEditor start, fm transaction via ktx show")
            val dialog = ImageTemplateEditorDialog()
            dialog.init(
                currentBase64, currentSimilarity, currentSearchMode,
                currentSearchRegion, currentDelayMs, currentTimeoutMs, onCompleted
            )
            templateCallback = { bitmap, region ->
                TraceFileLog.log("ImageTemplateEditorDialog: template delivered via callback")
                dialog.onTemplateCaptured(bitmap, region)
            }
            TraceFileLog.log("ImageTemplateEditorDialog: init done, callback registered")
            try {
                dialog.show(fm)
                TraceFileLog.log("ImageTemplateEditorDialog: shown")
            } catch (t: Throwable) {
                TraceFileLog.log("ImageTemplateEditorDialog: show failed - ${t.stackTraceToString()}")
                templateCallback = null
            }
        }

        /**
         * Called by the floating inspector when a template has been
         * captured and cropped.
         */
        fun deliverTemplate(bitmap: Bitmap, region: android.graphics.Rect? = null) {
            templateCallback?.invoke(bitmap, region)
        }
    }
}