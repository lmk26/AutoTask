/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import top.xjunz.shared.utils.illegalArgument
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.autostart.AutoStartUtil
import top.xjunz.tasker.databinding.FragmentAboutBinding
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboardMode
import top.xjunz.tasker.engine.applet.clipboard.RuleTestMode
import top.xjunz.tasker.ktx.compress
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.observe
import top.xjunz.tasker.ktx.observeError
import top.xjunz.tasker.ktx.observeTransient
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ktx.viewUrlSafely
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.ui.ai.AiConfigDialog
import top.xjunz.tasker.ui.ai.AiHistoryDialog
import top.xjunz.tasker.ui.ai.BackupPolicyDialog
import top.xjunz.tasker.service.currentService
import top.xjunz.tasker.service.floatingInspector
import top.xjunz.tasker.service.isFloatingInspectorShown
import top.xjunz.tasker.service.isPremium
import top.xjunz.tasker.service.serviceController
import top.xjunz.tasker.task.storage.TaskStorage
import top.xjunz.tasker.task.storage.TaskStorage.X_TASK_FILE_ARCHIVE_SUFFIX
import top.xjunz.tasker.task.storage.TaskStorage.fileOnStorage
import top.xjunz.tasker.task.storage.TaskStorage.getFileName
import top.xjunz.tasker.ui.base.BaseFragment
import top.xjunz.tasker.ui.main.MainViewModel.Companion.peekMainViewModel
import top.xjunz.tasker.ui.purchase.PurchaseDialog
import top.xjunz.tasker.ui.purchase.PurchaseDialog.Companion.showPurchaseDialog
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.Feedbacks
import top.xjunz.tasker.util.formatCurrentTime
import java.util.zip.ZipOutputStream

/**
 * @author xjunz 2023/03/01
 */
class AboutFragment : BaseFragment<FragmentAboutBinding>(), ScrollTarget,
    ActivityResultCallback<Uri?> {

    private class InnerViewModel : ViewModel() {

        val onSaveToStorageError = MutableLiveData<Throwable>()

        /** Snapshot ready to share; observed by the host activity's share sheet. */
        val onLogExportReady = MutableLiveData<java.io.File>()

        /** Nothing to share (empty window / file disappeared mid-copy). */
        val onLogExportEmpty = MutableLiveData<Int>()

        val onLogExportError = MutableLiveData<Throwable>()

        /**
         * Builds the shareable log snapshot off the main thread and publishes it.
         * [retentionHours] is only used for the header line the recipient reads.
         */
        fun exportLog(retentionHours: Int) {
            viewModelScope.async {
                val file = withContext(Dispatchers.IO) {
                    runCatching {
                        val f = top.xjunz.tasker.util.LogExporter.buildShareableCopy(retentionHours)
                        if (f != null) {
                            top.xjunz.shared.trace.TraceFileLog.log(
                                "LogExporter: exported ${f.length()} bytes to ${f.name}"
                            )
                        }
                        f
                    }
                }
                file.onSuccess {
                    if (it != null) onLogExportReady.postValue(it)
                    else onLogExportEmpty.postValue(retentionHours)
                }.onFailure {
                    onLogExportError.postValue(it)
                }
            }.invokeOnCompletion {
                if (it != null && it !is CancellationException) {
                    onLogExportError.postValue(it)
                }
            }
        }

        fun saveTasksArchiveToStorage(contentResolver: ContentResolver, uri: Uri) {
            viewModelScope.async {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use {
                        ZipOutputStream(it).use { zip ->
                            TaskStorage.getAllTasks().forEach { task ->
                                zip.compress(task.fileOnStorage, task.getFileName(false))
                            }
                        }
                    }
                }
                toast(R.string.saved_to_storage)
            }.invokeOnCompletion {
                if (it != null && it !is CancellationException) {
                    onSaveToStorageError.postValue(it)
                }
            }
        }
    }

    private val viewModel by viewModels<InnerViewModel>()

    private lateinit var saveToSAFLauncher: ActivityResultLauncher<String>

    private val adapter by lazy {
        AboutOptionAdapter(MainOption.ALL_OPTIONS) { view, option ->
            onOptionClicked(view, option)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        saveToSAFLauncher =
            registerForActivityResult(object : ActivityResultContract<String, Uri?>() {
                override fun createIntent(context: Context, input: String): Intent {
                    return Intent.createChooser(
                        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("*/*").putExtra(Intent.EXTRA_TITLE, input),
                        R.string.select_export_path.str
                    )
                }

                override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
                    if (resultCode == Activity.RESULT_CANCELED) toast(R.string.cancelled)
                    return intent?.data
                }
            }, this)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvOption.adapter = adapter
        val mvm = peekMainViewModel()
        observe(mvm.appbarHeight) {
            binding.rvOption.updatePadding(top = it)
        }
        observe(mvm.paddingBottom) {
            binding.rvOption.updatePadding(bottom = it)
        }
        observe(PremiumMixin.premiumStatusLiveData) {
            adapter.notifyItemChanged(
                MainOption.ALL_OPTIONS.indexOf(MainOption.PremiumStatus), true
            )
            adapter.notifyItemChanged(
                MainOption.ALL_OPTIONS.indexOf(MainOption.AutoStart), true
            )
        }
        observe(app.updateInfo) {
            adapter.notifyItemChanged(
                MainOption.ALL_OPTIONS.indexOf(MainOption.VersionInfo), true
            )
        }
        observeError(viewModel.onSaveToStorageError)
        // Hand the snapshot to the host activity's existing share sheet
        // (`MainViewModel.requestShareFile` → Intent.ACTION_SEND via FileProvider),
        // the same channel task export already uses. Transient so a rotation does
        // not re-open the picker for a snapshot the user already dismissed.
        observeTransient(viewModel.onLogExportReady) {
            mvm.requestShareFile.value = it
        }
        observe(viewModel.onLogExportEmpty) {
            toast(R.string.tip_export_debug_log_empty.format(it))
        }
        observeError(viewModel.onLogExportError)
    }

    private fun onOptionClicked(view: View, option: MainOption) {
        fun updateOption() {
            adapter.notifyItemChanged(MainOption.ALL_OPTIONS.indexOf(option))
        }
        when (option) {
            MainOption.Feedback -> {
                val menu = PopupMenu(requireContext(), view, Gravity.END)
                menu.inflate(R.menu.feedbacks)
                menu.setOnMenuItemClickListener {
                    when (it.itemId) {
                        R.id.item_feedback_github_issues ->
                            requireContext().viewUrlSafely(
                                "https://github.com/chenyubo10665/AutoTask/issues"
                            )

                        R.id.item_feedback_email ->
                            android.widget.Toast.makeText(
                                requireContext(),
                                R.string.feedback_email_empty,
                                android.widget.Toast.LENGTH_SHORT
                            ).show()

                        R.id.item_feedback_group -> top.xjunz.tasker.util.Feedbacks.addGroup()
                    }
                    return@setOnMenuItemClickListener true
                }
                menu.show()
            }

            MainOption.About -> {
                /* no-op */
            }

            MainOption.BubbleSettings -> {
                /* Handled by custom view holder */
            }

            MainOption.NightMode -> {
                val popupMenu = PopupMenu(requireContext(), view, Gravity.END)
                popupMenu.inflate(R.menu.night_modes)
                popupMenu.setOnMenuItemClickListener {
                    val mode = when (it.itemId) {
                        R.id.item_turn_on -> {
                            AppCompatDelegate.MODE_NIGHT_YES
                        }

                        R.id.item_turn_off -> {
                            AppCompatDelegate.MODE_NIGHT_NO
                        }

                        R.id.item_follow_system -> {
                            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                        }

                        else -> illegalArgument()
                    }
                    if (Preferences.nightMode != mode) {
                        AppCompatDelegate.setDefaultNightMode(mode)
                        if (isFloatingInspectorShown) {
                            floatingInspector.viewModel.onConfigurationChanged()
                        }
                        Preferences.nightMode = mode
                        updateOption()
                    }
                    return@setOnMenuItemClickListener true
                }
                popupMenu.show()
            }

            MainOption.PremiumStatus -> PurchaseDialog().show(childFragmentManager)
            MainOption.AiConfig -> AiConfigDialog().apply {
                onSaved = { adapter.notifyItemChanged(MainOption.ALL_OPTIONS.indexOf(option)) }
            }.show(childFragmentManager)
            MainOption.AiHistory -> AiHistoryDialog().show(childFragmentManager)
            MainOption.BackupPolicy -> BackupPolicyDialog().apply {
                onChanged = { adapter.notifyItemChanged(MainOption.ALL_OPTIONS.indexOf(option)) }
            }.show(childFragmentManager)
            MainOption.VersionInfo -> VersionInfoDialog().show(childFragmentManager)
            MainOption.AutoStart -> {
                if (!isPremium) {
                    showPurchaseDialog(R.string.tip_auto_start_need_premium)
                } else {
                    AutoStartUtil.toggleAutoStart(!AutoStartUtil.isAutoStartEnabled)
                    updateOption()
                }
            }

            // How long a shell command may run before it is judged as timed out. The action only
            // runs in the privileged process, which cannot read the shared preferences, so the
            // value is pushed over the AIDL bridge as well.
            MainOption.ShellCommandTimeout -> {
                val popupMenu = PopupMenu(requireContext(), view, Gravity.END)
                popupMenu.inflate(R.menu.shell_command_timeouts)
                popupMenu.setOnMenuItemClickListener {
                    val millis = when (it.itemId) {
                        R.id.item_shell_timeout_10s -> 10_000L
                        R.id.item_shell_timeout_30s -> 30_000L
                        R.id.item_shell_timeout_60s -> 60_000L
                        R.id.item_shell_timeout_5m -> 300_000L
                        R.id.item_shell_timeout_10m -> 600_000L
                        else -> return@setOnMenuItemClickListener false
                    }
                    Preferences.shellCommandTimeoutMillis = millis.toInt()
                    // Keep the privileged process in sync; it cannot read the shared
                    // preferences itself. The remote service may be dead at this moment,
                    // so swallow the binder failure instead of crashing the UI.
                    runCatching {
                        top.xjunz.tasker.service.controller.ShizukuAutomatorServiceController
                            .remoteService?.setShellCommandTimeoutMillis(millis)
                    }
                    updateOption()
                    toast(R.string.shell_command_timeout_changed.format((millis / 1000).toInt()))
                    true
                }
                popupMenu.show()
            }

            MainOption.HideFromRecents -> {
                Preferences.hideFromRecents = !Preferences.hideFromRecents
                // Apply immediately to the running task instead of waiting for a relaunch.
                runCatching {
                    activity?.getSystemService(android.app.ActivityManager::class.java)
                        ?.appTasks?.firstOrNull()
                        ?.setExcludeFromRecents(Preferences.hideFromRecents)
                }
                updateOption()
                if (Preferences.hideFromRecents) toast(R.string.tip_hide_from_recents)
            }

            // Where a copied rule is kept. Switching is instant and applies to the next copy;
            // an existing in-app payload stays pasteable so a mode flip never loses the user's copy.
            MainOption.RuleCopyMode -> {
                val popupMenu = PopupMenu(requireContext(), view, Gravity.END)
                popupMenu.inflate(R.menu.rule_copy_modes)
                popupMenu.setOnMenuItemClickListener {
                    val mode = when (it.itemId) {
                        R.id.item_copy_mode_in_app -> RuleClipboardMode.IN_APP
                        R.id.item_copy_mode_clipboard -> RuleClipboardMode.CLIPBOARD
                        else -> return@setOnMenuItemClickListener false
                    }
                    Preferences.ruleCopyMode = mode.value
                    updateOption()
                    if (mode == RuleClipboardMode.CLIPBOARD) {
                        toast(R.string.tip_rule_copy_mode)
                    }
                    true
                }
                popupMenu.show()
            }

            // How "测试规则" behaves. Switching is instant and applies to the very next test;
            // defaults to real execution, exactly like the closed-source original.
            MainOption.RuleTestMode -> {
                val popupMenu = PopupMenu(requireContext(), view, Gravity.END)
                popupMenu.inflate(R.menu.rule_test_modes)
                popupMenu.setOnMenuItemClickListener {
                    val mode = when (it.itemId) {
                        R.id.item_test_mode_execute -> RuleTestMode.EXECUTE
                        R.id.item_test_mode_static -> RuleTestMode.STATIC
                        else -> return@setOnMenuItemClickListener false
                    }
                    Preferences.ruleTestMode = mode.value
                    updateOption()
                    if (mode == RuleTestMode.STATIC) {
                        toast(R.string.rule_test_mode_static)
                    } else {
                        toast(R.string.tip_rule_test_mode)
                    }
                    true
                }
                popupMenu.show()
            }

            MainOption.WakeLock -> {
                Preferences.enableWakeLock = !Preferences.enableWakeLock
                if (serviceController.isServiceRunning) {
                    if (Preferences.enableWakeLock) {
                        currentService.acquireWakeLock()
                    } else {
                        currentService.releaseWakeLock()
                    }
                }
                updateOption()
            }

            MainOption.DebugLog -> {
                fun setDebugLogEnabled(enabled: Boolean) {
                    Preferences.enableDebugLog = enabled
                    top.xjunz.shared.trace.TraceFileLog.enabled = enabled
                    // Keep the privileged process's log switch in sync; it
                    // cannot read the shared preferences itself. The remote
                    // service may be dead at this moment, so swallow the binder
                    // failure instead of crashing the UI.
                    runCatching {
                        top.xjunz.tasker.service.controller.ShizukuAutomatorServiceController.remoteService
                            ?.setDebugLogEnabled(enabled)
                    }
                    updateOption()
                }
                if (Preferences.enableDebugLog) {
                    setDebugLogEnabled(false)
                } else {
                    // Turning on makes the app keep writing trace.log to
                    // local storage, so confirm with the user first.
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.debug_log)
                        .setMessage(R.string.tip_debug_log_enable_confirm)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.ok) { _, _ ->
                            setDebugLogEnabled(true)
                        }
                        .show()
                }
            }

            // Rolling window of trace.log. Applies to the next prune; no restart needed.
            MainOption.DebugLogRetention -> {
                val popupMenu = PopupMenu(requireContext(), view, Gravity.END)
                popupMenu.inflate(R.menu.debug_log_retentions)
                popupMenu.setOnMenuItemClickListener {
                    val hours = when (it.itemId) {
                        R.id.item_retention_3h -> top.xjunz.shared.trace.TraceFileLog.RETENTION_3_HOURS
                        R.id.item_retention_6h -> top.xjunz.shared.trace.TraceFileLog.RETENTION_6_HOURS
                        else -> return@setOnMenuItemClickListener false
                    }
                    Preferences.debugLogRetentionHours = hours
                    top.xjunz.shared.trace.TraceFileLog.retentionHours = hours
                    updateOption()
                    toast(R.string.debug_log_retention_changed.format(hours))
                    true
                }
                popupMenu.show()
            }

            // Share the local trace.log through the system share sheet (QQ, mail, …).
            // Three distinct outcomes, because a silent no-op is what makes a user
            // report "导出没反应" instead of "日志没开".
            MainOption.ExportDebugLog -> {
                if (!Preferences.enableDebugLog) {
                    toast(R.string.tip_export_debug_log_need_enable)
                    return
                }
                val retention = top.xjunz.shared.trace.TraceFileLog.normalizedRetention(
                    Preferences.debugLogRetentionHours
                )
                viewModel.exportLog(retention)
            }

            MainOption.ExportTasks -> {
                toast(R.string.select_export_path)
                saveToSAFLauncher.launch(
                    R.string.format_task_archive_name.format(
                        formatCurrentTime(), X_TASK_FILE_ARCHIVE_SUFFIX
                    )
                )
            }

            else -> {
                /* Handled by custom view holders */
            }
        }
    }

    override fun getScrollTarget(): RecyclerView? {
        return if (isAdded) binding.rvOption else null
    }

    override fun onActivityResult(result: Uri?) {
        if (result == null) return
        viewModel.saveTasksArchiveToStorage(requireActivity().contentResolver, result)
    }
}