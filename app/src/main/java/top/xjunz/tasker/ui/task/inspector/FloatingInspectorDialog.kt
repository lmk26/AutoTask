/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.inspector

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.databinding.DialogFloatingInspectorBinding
import top.xjunz.tasker.ktx.*
import top.xjunz.tasker.service.A11yAutomatorService
import top.xjunz.tasker.service.a11yAutomatorService
import top.xjunz.tasker.service.controller.A11yAutomatorServiceController
import top.xjunz.tasker.service.floatingInspector
import top.xjunz.tasker.service.isFloatingInspectorShown
import top.xjunz.tasker.task.inspector.FloatingInspector
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.ui.base.BaseBottomSheetDialog
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.ShizukuUtil

/**
 * @author xjunz 2022/10/09
 */
class FloatingInspectorDialog : BaseBottomSheetDialog<DialogFloatingInspectorBinding>() {

    private lateinit var overlaySettingLauncher: ActivityResultLauncher<Intent>

    private lateinit var accessibilitySettingsLauncher: ActivityResultLauncher<Intent>

    private class InnerViewModel : ViewModel() {

        var checkedViewId: Int = R.id.rb_mode_shizuku

        val isBinding = MutableLiveData<Boolean>()

        val onError = MutableLiveData<Throwable>()

        var mode = InspectorMode.COMPONENT

        var doOnSucceeded: Runnable? = null

        fun enableA11yServiceRemoteExecCmd() {
            val className = "${BuildConfig.APPLICATION_ID}/${A11yAutomatorService::class.java.name}"
            // `SystemServiceHelper.getSystemService(String)` is plain `ServiceManager.getService`
            // with no recovery path, and on low-API devices it returns null for "settings"
            // (the original author left the same note here). Wrapping null in
            // ShizukuBinderWrapper throws NullPointerException from `Objects.requireNonNull`
            // inside its constructor, which surfaced as a bare "发生错误" dialog when the user
            // tapped 启用 for a one-shot task run.
            //
            // The settings service is only used to reach `SHELL_COMMAND_TRANSACTION`, so when the
            // binder is unavailable fall back to running the same command through Shizuku's
            // `newProcess`, which is the path A11yAutoEnabler already uses successfully on this
            // device. Only when that also fails do we report an error.
            val settingsBinder = runCatching { SystemServiceHelper.getSystemService("settings") }
                .getOrNull()
            if (settingsBinder != null) {
                logcat("FloatingInspectorDialog: settings binder OK, execShellCmd")
                ShizukuBinderWrapper(settingsBinder)
                    .execShellCmd("put", "secure", "enabled_accessibility_services", className)
                return
            }
            logcat("FloatingInspectorDialog: settings binder unavailable, trying shell fallback")
            val output = runViaShizukuShell(
                "settings put secure enabled_accessibility_services '$className'"
            )
            if (output == null) {
                logcat("FloatingInspectorDialog: shell fallback unavailable")
                throw IllegalStateException(
                    "Neither the settings binder nor Shizuku shell is available"
                )
            }
            logcat("FloatingInspectorDialog: shell fallback executed, out=[$output]")
        }

        /**
         * Runs a shell command in the Shizuku (shell uid) process and returns its stdout.
         *
         * @return the command output, or `null` when Shizuku's hidden `newProcess` entry point
         * cannot be reached (not running, no permission, API shape changed...).
         */
        private fun runViaShizukuShell(command: String): String? {
            return runCatching {
                val method = Shizuku::class.java.getDeclaredMethod(
                    "newProcess", Array<String>::class.java,
                    Array<String>::class.java, String::class.java
                )
                method.isAccessible = true
                val process = method.invoke(null, arrayOf("sh", "-c", command), null, null)
                    as? Process ?: return@runCatching null
                val out = process.inputStream.bufferedReader().readText()
                process.waitFor()
                out
            }.getOrNull()
        }

        fun enableA11yService() {
            viewModelScope.launch {
                try {
                    isBinding.value = true
                    if (A11yAutomatorService.get() == null) {
                        A11yAutomatorService.FLAG_REQUEST_INSPECTOR_MODE = true
                    }
                    enableA11yServiceRemoteExecCmd()
                    // Wait for the service to be pulled up
                    val start = SystemClock.uptimeMillis()
                    while (A11yAutomatorService.get() == null
                        && SystemClock.uptimeMillis() - start <= 1000
                    ) {
                        delay(50)
                    }
                } catch (t: Throwable) {
                    onError.value = t
                }
                isBinding.value = false
            }
        }
    }

    private val viewModel by viewModels<InnerViewModel>()

    private fun showInspectorAndDismissSelf() {
        TraceFileLog.log("FloatingInspectorDialog: showInspectorAndDismissSelf mode=${viewModel.mode} isShown=$isFloatingInspectorShown")
        // No startup toast for image capture: the toast overlaps the
        // screenshot and would spoil the captured frame.
        if (viewModel.mode != InspectorMode.IMAGE_CAPTURE) {
            if (isFloatingInspectorShown) {
                if (floatingInspector.mode == viewModel.mode) {
                    toast(R.string.tip_floating_inspector_enabled)
                } else {
                    toast(R.string.format_switch_mode.format(viewModel.mode.label))
                }
            } else {
                toast(R.string.tip_floating_inspector_enabled)
            }
        }
        a11yAutomatorService.showFloatingInspector(viewModel.mode)
        if (viewModel.mode == InspectorMode.COMPONENT) {
            a11yAutomatorService.startListeningComponentChanges()
        }
        viewModel.doOnSucceeded?.run()
        dismiss()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overlaySettingLauncher = registerForActivityResult(StartActivityForResult()) {
            updateOverlayGrantButton()
            if (FloatingInspector.isReady())
                showInspectorAndDismissSelf()
            if (!Settings.canDrawOverlays(app))
                toast(R.string.grant_failed)
        }
        accessibilitySettingsLauncher = registerForActivityResult(StartActivityForResult()) {
            if (FloatingInspector.isReady())
                showInspectorAndDismissSelf()
            if (A11yAutomatorService.get() == null)
                toast(R.string.grant_failed)
        }
    }

    fun doOnSucceeded(block: Runnable) = doWhenCreated {
        viewModel.doOnSucceeded = block
    }

    fun setMode(mode: InspectorMode) = doWhenCreated {
        viewModel.mode = mode
    }

    private fun <T> launchIntentSafely(launcher: ActivityResultLauncher<T>, param: T) =
        runCatching {
            launcher.launch(param)
        }.isSuccess


    private fun launchOverlaySettings() {
        toast(R.string.pls_enable_overlay_manually)
        launchIntentSafely(
            overlaySettingLauncher,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                .setData(Uri.parse("package:${BuildConfig.APPLICATION_ID}"))
        )
    }

    private fun launchAccessibilitySettings() {
        if (A11yAutomatorService.get() == null) {
            A11yAutomatorService.FLAG_REQUEST_INSPECTOR_MODE = true
        }
        toast(R.string.pls_start_a11y_service_manually)
        launchIntentSafely(
            accessibilitySettingsLauncher, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        )
    }

    private fun updateOverlayGrantButton() {
        if (Settings.canDrawOverlays(app)) {
            binding.btnGrant.isEnabled = false
            binding.btnGrant.text = R.string.granted.text
            binding.btnGrant.icon = null
        } else {
            binding.btnGrant.isEnabled = true
            binding.btnGrant.text = R.string.goto_grant.text
            binding.btnGrant.icon = R.drawable.ic_chevron_right_24px.getDrawable()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        TraceFileLog.log("FloatingInspectorDialog: onCreateView isReady=${FloatingInspector.isReady()} mode=${viewModel.mode}")
        if (FloatingInspector.isReady()) {
            showInspectorAndDismissSelf()
            return null
        }
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        updateOverlayGrantButton()
        binding.btnCancel.setOnClickListener {
            dismiss()
        }
        binding.rgModes.check(viewModel.checkedViewId)
        binding.rgModes.setOnCheckedChangeListener { _, checkedId ->
            viewModel.checkedViewId = checkedId
        }
        binding.btnGrant.setNoDoubleClickListener {
            launchOverlaySettings()
        }
        binding.btnEnable.setNoDoubleClickListener {
            if (!Settings.canDrawOverlays(app)) {
                launchOverlaySettings()
            } else {
                if (viewModel.checkedViewId == R.id.rb_mode_shizuku) {
                    ShizukuUtil.ensureShizukuEnv {
                        viewModel.enableA11yService()
                    }
                } else if (viewModel.checkedViewId == R.id.rb_mode_a11y) {
                    launchAccessibilitySettings()
                }
            }
        }
        observeError(viewModel.onError)
        var progress: AlertDialog? = null
        observeNotNull(viewModel.isBinding) {
            if (it) {
                progress = makeProgressDialog().show()
            } else {
                progress?.dismiss()
                if (A11yAutomatorServiceController.isServiceRunning) {
                    // Successfully enabled
                    viewModel.isBinding.value = null
                    if (FloatingInspector.isReady()) {
                        showInspectorAndDismissSelf()
                        return@observeNotNull
                    }
                } else {
                    toast(R.string.launch_failed)
                }
            }
        }
    }
}