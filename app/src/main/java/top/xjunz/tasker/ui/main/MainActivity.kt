/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.Manifest
import android.annotation.SuppressLint
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.app.ActivityManager
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.*
import android.content.res.Configuration
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.behavior.HideBottomViewOnScrollBehavior
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.MaterialShapeDrawable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import top.xjunz.tasker.engine.dto.XTaskJson
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.shared.utils.illegalArgument
import top.xjunz.tasker.*
import top.xjunz.tasker.api.DownloadProgress
import top.xjunz.tasker.api.UpdatePromptKind
import top.xjunz.tasker.api.decideUpdatePrompt
import top.xjunz.tasker.api.isBetaVersion
import top.xjunz.tasker.databinding.ActivityMainBinding
import top.xjunz.tasker.databinding.LayoutProgressBinding
import top.xjunz.tasker.engine.applet.util.hierarchy
import top.xjunz.tasker.engine.dto.XTaskDTO
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.*
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.ManualTriggerForegroundService
import top.xjunz.tasker.service.floatingInspector
import top.xjunz.tasker.service.isAutomationAlreadyRegistered
import top.xjunz.tasker.service.isPremium
import top.xjunz.tasker.service.OperatingMode
import top.xjunz.tasker.service.controller.RootPermissionDeniedException
import top.xjunz.tasker.service.serviceController
import top.xjunz.tasker.task.applet.option.AppletOptionFactory
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.runtime.LocalTaskManager.isEnabled
import top.xjunz.tasker.task.runtime.ResidentTaskScheduler
import top.xjunz.tasker.task.storage.LegacyTaskImporter
import top.xjunz.tasker.task.storage.TaskStorage
import top.xjunz.tasker.ui.task.ImportProgressDialog
import top.xjunz.tasker.ui.base.DialogStackMixin
import top.xjunz.tasker.ui.outer.GlobalCrashHandler
import top.xjunz.tasker.ui.purchase.PurchaseDialog.Companion.showPurchaseDialog
import top.xjunz.tasker.ui.service.ServiceStarterDialog
import top.xjunz.tasker.ui.service.showOperatingModeSwitcher
import top.xjunz.tasker.ui.task.editor.FlowEditorDialog
import top.xjunz.tasker.ui.task.inspector.FloatingInspectorDialog
import top.xjunz.tasker.ui.task.showcase.*
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.ClickListenerUtil.setOnDoubleClickListener
import top.xjunz.tasker.util.ShizukuUtil
import java.io.File
import java.util.*
import java.util.concurrent.TimeoutException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * @author xjunz 2021/6/20 21:05
 */
class MainActivity : AppCompatActivity(), DialogStackManager.Callback {

    private val mainViewModel by viewModels<MainViewModel>()

    private val binding: ActivityMainBinding by lazy {
        ActivityMainBinding.inflate(layoutInflater)
    }

    private val viewModel by viewModels<TaskShowcaseViewModel>()

    private val scrollTargets = arrayOfNulls<ScrollTarget>(4)

    private lateinit var fabBehaviour: HideBottomViewOnScrollBehavior<View>

    private val bottomItemIds
        get() = intArrayOf(
            R.id.item_running_tasks,
            R.id.item_resident_tasks,
            R.id.item_oneshot_tasks
        )

    private val viewPagerAdapter by lazy {
        object : FragmentStateAdapter(this) {

            override fun getItemCount(): Int = 4

            override fun createFragment(position: Int): Fragment {
                val f = when (position) {
                    0 -> EnabledTaskFragment()
                    1 -> ResidentTaskFragment()
                    2 -> OneshotTaskFragment()
                    3 -> AboutFragment()
                    else -> illegalArgument()
                }
                scrollTargets[position] = f
                return f
            }
        }
    }

    private var currentOperatingFile: File? = null

    private lateinit var fileShareLauncher: ActivityResultLauncher<Intent>

    private lateinit var saveToSAFLauncher: ActivityResultLauncher<Intent>

    override fun onCreate(savedInstanceState: Bundle?) {
        // Publish the theme before super.onCreate(): the fragment manager
        // restores fragments from the saved instance state inside
        // super.onCreate(), and those fragments resolve theme attributes
        // (ColorScheme) while they are being restored. Setting it afterwards
        // meant a recreated activity (e.g. after a rotation) resolved colors
        // against the destroyed activity's theme.
        app.setAppTheme(theme)
        super.onCreate(savedInstanceState)
        // Hide this activity's card from the system recents (task switcher).
        //
        // `AppTask.setExcludeFromRecents` is the official switch (API 21+); there is no
        // Activity-level call for it, and the manifest attribute is static. This has to run
        // after `super.onCreate` because the task record exists by then. Changing the setting
        // therefore takes effect immediately for the current task, and survives relaunches
        // because it is applied on every create.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val am = getSystemService(ActivityManager::class.java)
                am?.appTasks?.firstOrNull()?.setExcludeFromRecents(Preferences.hideFromRecents)
            } catch (_: Throwable) {}
        }
        val lightTheme = resources.getBoolean(R.bool.lightTheme)
        if ((lightTheme && Preferences.nightMode == AppCompatDelegate.MODE_NIGHT_YES)
            || (!lightTheme && Preferences.nightMode == AppCompatDelegate.MODE_NIGHT_NO)
        ) {
            AppCompatDelegate.setDefaultNightMode(Preferences.nightMode)
            return // recreate
        }
        // Edge-to-edge is enforced for apps targeting Android 16 (API 36): the
        // window can no longer opt out, and statusBarColor/navigationBarColor
        // are ignored by the platform. enableEdgeToEdge() makes both system
        // bars transparent and picks the right icon contrast for the theme;
        // the app bar and bottom bar consume the insets themselves below.
        enableEdgeToEdge()
        fileShareLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                currentOperatingFile?.delete()
                currentOperatingFile = null
            }
        saveToSAFLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                currentOperatingFile?.delete()
            }
        setContentView(binding.root)
        initViews()
        observeData()
        initServiceController()
        DialogStackManager.setCallback(this)
        if (!Preferences.privacyPolicyAcknowledged) {
            PrivacyPolicyDialog().show(supportFragmentManager)
        }
        // The post-update celebration (confetti + bundled changelog), once per
        // installed version. Must run before checkForUpdates() flips
        // showUpdateDialog; both dialogs may appear on the same launch.
        ChangelogDialog.maybeShow(this)
        mainViewModel.checkForUpdates()
        if (intent.action == Intent.ACTION_VIEW && intent.scheme == "content") {
            mainViewModel.requestImportTask.value = intent
        }
        GlobalCrashHandler.init()
        requestBatteryOptimizationIfNeeded()
    }

    /**
     * 申请一次"忽略电池优化"，让常驻触发任务（蓝牙连接、亮屏等）在后台更可靠地运行。
     * 直接请求不可用时退回到电池优化设置页。
     */
    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationIfNeeded() {
        if (Preferences.ignoreBatteryOptimizationAsked) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        Preferences.ignoreBatteryOptimizationAsked = true
        val pm = getSystemService(PowerManager::class.java)
        if (pm?.isIgnoringBatteryOptimizations(packageName) == true) return
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {}
        }
    }

    private var isExited = false

    override fun onDialogPush(stack: Stack<DialogStackManager.StackEntry>) {
        if (!DialogStackManager.isVisible(null) && !isExited) {
            DialogStackMixin.animateExit(window)
            isExited = true
        }
    }

    override fun onDialogPop(stack: Stack<DialogStackManager.StackEntry>) {
        if (DialogStackManager.isVisible(null) && isExited) {
            DialogStackMixin.animateReturn(window)
            isExited = false
        }
    }

    private fun initServiceController() {
        serviceController.setStateListener(mainViewModel)
        serviceController.bindExistingServiceIfExists()
    }

    override fun onResume() {
        super.onResume()
        serviceController.syncStatus()
        // 保持手动触发悬浮球常驻：它只在当前前台应用配了对应的手动触发任务时才显示。
        if (!ManualTriggerForegroundService.isRunning) {
            try { ManualTriggerForegroundService.start(this) } catch (_: Throwable) {}
        }
    }

    private fun observeData() {
        observeTransient(viewModel.requestEditTask) {
            val task = it.first
            val prevChecksum = task.checksum
            FlowEditorDialog().initBase(task, false).doOnTaskEdited {
                viewModel.updateTask(prevChecksum, task)
            }.setFlowToNavigate(it.second?.hierarchy).show(supportFragmentManager)
        }
        observeTransient(viewModel.requestTrackTask) {
            FlowEditorDialog().initBase(it, true).setTrackMode().show(supportFragmentManager)
        }
        observeTransient(viewModel.requestToggleTask) { task ->
            when (task.metadata.taskType) {
                XTask.TYPE_RESIDENT -> {
                    val title = if (task.isEnabled) R.string.prompt_disable_task.text
                    else R.string.prompt_enable_task.text
                    makeSimplePromptDialog(msg = title) {
                        if (!task.isEnabled && !isPremium && LocalTaskManager.getEnabledResidentTasks().size ==
                            ResidentTaskScheduler.MAX_ENABLED_RESIDENT_TASKS_FOR_NON_PREMIUM_USER
                        ) {
                            showPurchaseDialog(R.string.tip_purchase_premium_max_resident_tasks)
                        } else {
                            viewModel.toggleTask(task)
                        }
                    }.setNeutralButton(
                        if (task.isEnabled) R.string.disable_all_tasks else R.string.enable_all_tasks
                    ) { _, _ ->
                        val tasks = TaskStorage.getAllTasks().filter {
                            it.isResident && it.isEnabled == task.isEnabled
                        }.toList()
                        if (!task.isEnabled && !isPremium && tasks.size + LocalTaskManager.getEnabledResidentTasks().size >
                            ResidentTaskScheduler.MAX_ENABLED_RESIDENT_TASKS_FOR_NON_PREMIUM_USER
                        ) {
                            showPurchaseDialog(R.string.tip_purchase_premium_max_resident_tasks)
                        } else {
                            tasks.forEach {
                                viewModel.toggleTask(it)
                            }
                        }
                    }.show().also {
                        it.getButton(DialogInterface.BUTTON_NEUTRAL)
                            .setTextColor(ColorScheme.colorError)
                    }
                }

                XTask.TYPE_ONESHOT -> {
                    if (!serviceController.isServiceRunning) {
                        if (Preferences.startTaskWithRememberedMode) {
                            // Start the service with the mode remembered last time and
                            // launch the task assistant as soon as it is ready.
                            pendingTaskAssistantLaunch = true
                            serviceController.bindService()
                        } else {
                            ServiceStarterDialog().show(supportFragmentManager)
                        }
                    } else {
                        showOneshotTaskAssistant()
                    }
                }
            }
        }
        observeDangerousConfirmation(
            viewModel.requestDeleteTask, R.string.prompt_delete_task, R.string.delete
        ) {
            viewModel.deleteRequestedTask()
        }
        observeTransient(viewModel.onNewTaskAdded) {
            when (it.metadata.taskType) {
                XTask.TYPE_ONESHOT -> {
                    binding.viewPager.currentItem = 2
                }

                XTask.TYPE_RESIDENT -> {
                    binding.viewPager.currentItem = 1
                }
            }
        }
        observeTransient(viewModel.requestAddNewTasks) {
            viewModel.addRequestedTasks()
        }
        observeTransient(viewModel.onTaskDeleted) {
            fabBehaviour.slideUp(binding.fabAction)
        }
        observe(mainViewModel.isServiceRunning) {
            binding.btnServiceControl.isActivated = it
            if (it) {
                binding.btnServiceControl.setText(R.string.stop_service)
                binding.btnServiceControl.setIconResource(R.drawable.ic_baseline_stop_24)
                viewModel.listenTaskPauseStateChanges()
                if (pendingTaskAssistantLaunch) {
                    pendingTaskAssistantLaunch = false
                    showOneshotTaskAssistant()
                }
            } else {
                binding.btnServiceControl.setText(R.string.start_service)
                binding.btnServiceControl.setIconResource(R.drawable.ic_baseline_play_arrow_24)
            }
        }
        observeDialog(mainViewModel.serviceBindingError) {
            pendingTaskAssistantLaunch = false
            if (it is RootPermissionDeniedException) {
                makeSimplePromptDialog(
                    title = R.string.tip,
                    msg = R.string.prompt_root_denied
                ).setPositiveButton(R.string.retry) { _, _ ->
                    serviceController.bindService()
                }.show()
            } else if (it is TimeoutException) {
                if (OperatingMode.CURRENT == OperatingMode.Root) {
                    makeSimplePromptDialog(msg = R.string.prompt_root_time_out)
                        .setTitle(R.string.error_occurred)
                        .setPositiveButton(R.string.retry) { _, _ ->
                            serviceController.bindService()
                        }.show()
                } else {
                    makeSimplePromptDialog(msg = R.string.prompt_shizuku_time_out).setTitle(R.string.error_occurred)
                        .setNegativeButton(R.string.launch_shizuku_manager) { _, _ ->
                            ShizukuUtil.launchShizukuManager()
                        }.setPositiveButton(R.string.retry) { _, _ ->
                            serviceController.bindService()
                        }.show()
                }
            } else {
                val error = if (it is Throwable) it.stackTraceToString() else it.toString()
                // Only the real UiAutomation clash deserves the dedicated hint.
                // Matching a bare "registered" here used to turn every unrelated
                // exception containing that word (e.g. the transient
                // "UiAutomationService ... already registered" left behind by a
                // just-upgraded privileged process) into a bogus "another
                // automation app is running" message.
                if (it is Throwable && it.isAutomationAlreadyRegistered()) {
                    makeSimplePromptDialog(
                        title = R.string.tip,
                        msg = R.string.error_automation_already_registered
                    ).show()
                } else {
                    showErrorDialog(error)
                }
            }
        }
        observeDangerousConfirmation(
            mainViewModel.stopServiceConfirmation, R.string.prompt_stop_service, R.string.stop
        ) {
            mainViewModel.toggleService()
        }
        observe(PremiumMixin.premiumStatusLiveData) {
            if (it && !upForGrabs) {
                binding.tvTitle.setDrawableEnd(R.drawable.ic_verified_24px)
            } else {
                binding.tvTitle.setDrawableEnd(null)
            }
        }
        observe(app.updateInfo) {
            // A beta release may be muted by 「不再提醒」; a stable release is
            // never muted. decideUpdatePrompt owns that rule so both sources
            // (Gitee first, GitHub fallback) share it.
            val isBeta = it.versionShort.isBetaVersion()
            val prompt = decideUpdatePrompt(
                hasUpdate = it.hasUpdates(),
                isBeta = isBeta,
                suppressBeta = Preferences.suppressBetaUpdates
            )
            if (prompt == UpdatePromptKind.NONE || !mainViewModel.showUpdateDialog) {
                return@observe
            }
            val onDismiss = { mainViewModel.showUpdateDialog = false }
            // Download the ABI-matching APK in-process (the release notes never
            // leave the app), then offer to install it. Both prompts share it.
            val onUpdate: (String) -> Unit = { url ->
                updateWithFallbackToast(url) { mainViewModel.downloadUpdate(it) }
            }
            if (prompt == UpdatePromptKind.BETA) {
                UpdatePromptDialog.showBeta(this, it, onDismiss, onUpdate)
            } else {
                UpdatePromptDialog.showNormal(this, it, onDismiss, onUpdate)
            }
        }
        observeTransient(mainViewModel.downloadingUpdate) {
            if (it) {
                showUpdateDownloadDialog()
            } else {
                dismissUpdateDownloadDialog()
            }
        }
        observe(mainViewModel.updateDownloadProgress) {
            renderUpdateDownloadProgress(it)
        }
        observeTransient(mainViewModel.updateDownloadedFile) { apk ->
            promptInstallUpdate(apk)
        }
        observeTransient(mainViewModel.updateDownloadError) { msg ->
            dismissUpdateDownloadDialog()
            makeSimplePromptDialog(msg = R.string.download_failed.format(msg)).show()
        }
        observeTransient(mainViewModel.requestShareFile) {
            // Sharing depends on the FileProvider declared in the manifest;
            // never let a broken provider config take the whole UI down.
            val uri = runCatching { it.makeContentUri() }.getOrNull()
            if (uri == null) {
                toast(R.string.failed)
                return@observeTransient
            }
            currentOperatingFile = it
            // A log snapshot shares through the same channel as a task archive;
            // only the chooser title differs so the sheet doesn't claim to be
            // sharing a task.
            val chooserTitle =
                if (it.name.endsWith(".log")) R.string.export_debug_log else R.string.share_this_task
            fileShareLauncher.launch(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .addCategory(Intent.CATEGORY_DEFAULT)
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .setType("*/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    chooserTitle.str
                )
            )
        }
        observeTransient(mainViewModel.requestImportTask) {
            handleImportTask(it)
        }
        mainViewModel.taskNumbers.forEachIndexed { index, ld ->
            observeNotNull(ld) {
                binding.bottomBar.getOrCreateBadge(bottomItemIds[index]).number = it
                binding.railBar.getOrCreateBadge(bottomItemIds[index]).number = it
            }
        }
    }

    private var pendingTaskAssistantLaunch = false

    private val bluetoothPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    /**
     * The `POST_NOTIFICATIONS` runtime permission gated all notifications since Android 13.
     * Without it the "post notification" applet fails, so ask for it here on the first
     * launch. It goes through the same `RequestMultiplePermissions` contract the Bluetooth
     * prompt already uses, and it is asked exactly once so a user who declines is not
     * nagged on every start.
     */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (Preferences.notificationPermissionRequested) return
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        Preferences.notificationPermissionRequested = true
        if (!granted) {
            notificationPermissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    /**
     * Bluetooth criteria and events require the runtime permission [Manifest.permission.BLUETOOTH_CONNECT]
     * since Android 12. Ask for it once, without disturbing the user repeatedly.
     */
    private fun ensureBluetoothPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (Preferences.bluetoothPermissionRequested) return
        val granted = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        Preferences.bluetoothPermissionRequested = true
        if (!granted) {
            bluetoothPermissionLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
        }
    }

    private fun showOneshotTaskAssistant() {
        FloatingInspectorDialog().setMode(InspectorMode.TASK_ASSISTANT)
            .doOnSucceeded {
                floatingInspector.viewModel.isCollapsed.value = false
            }.show(supportFragmentManager)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initViews() {
        binding.tvTitle.setOnDoubleClickListener {
            Preferences.showDragToMoveTip = true
            Preferences.showToggleRelationTip = true
            Preferences.showSwipeToRemoveTip = true
            Preferences.showLongClickToSelectTip = true
            PremiumMixin.clearPremium()
        }
        if (BuildConfig.DEBUG) {
            binding.tvTitle.setOnLongClickListener {
                error("Crash test!")
            }
        }
        binding.appBar.applySystemInsets { v, insets ->
            v.updatePadding(top = insets.top)
        }
        // Measure the app bar independently of inset delivery. If the insets never
        // arrive the app bar keeps no top padding, and the list would then keep a
        // zero top padding too and slide underneath it.
        binding.appBar.doOnPreDraw {
            if (mainViewModel.appbarHeight.value != it.height) {
                mainViewModel.appbarHeight.value = it.height
            }
        }
        binding.bottomBar.applySystemInsets { v, insets ->
            v.updatePadding(bottom = insets.bottom)
        }
        binding.fabAction.doOnPreDraw {
            mainViewModel.paddingBottom.value = it.height + binding.bottomBar.height
        }
        binding.bottomBar.background.let {
            it as MaterialShapeDrawable
            it.elevation = 4.dpFloat
            it.alpha = (.88 * 0xFF).toInt()
        }
        binding.btnServiceControl.setNoDoubleClickListener {
            if (it.isActivated) {
                mainViewModel.stopServiceConfirmation.value = true
            } else {
                ServiceStarterDialog().show(supportFragmentManager)
            }
        }
        binding.btnServiceControl.setOnLongClickListener {
            showOperatingModeSwitcher(this, mainViewModel)
            true
        }
        binding.fabAction.setNoDoubleClickListener {
            TaskCreatorDialog().show(supportFragmentManager)
        }
        ensureBluetoothPermissions()
        ensureNotificationPermission()
        binding.viewPager.adapter = viewPagerAdapter
        // Installed here and again on every configuration change (see configureNavForOrientation);
        // keeping it in one helper avoids the two copies drifting apart.
        installBottomBarListener()
        fabBehaviour =
            ((binding.fabAction.layoutParams as CoordinatorLayout.LayoutParams).behavior as HideBottomViewOnScrollBehavior<View>)
        binding.viewPager.registerOnPageChangeCallback(object :
            ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                super.onPageSelected(position)
                val isRail = binding.railBar.isVisible
                val navView = if (isRail) binding.railBar else binding.bottomBar
                navView.selectedItemId = navView.menu.getItem(position).itemId
                if (!isRail) {
                    ((binding.bottomBar.layoutParams as CoordinatorLayout.LayoutParams).behavior
                            as HideBottomViewOnScrollBehavior<View>).slideUp(
                        binding.bottomBar,
                        true
                    )
                }
                fabBehaviour.slideUp(binding.fabAction, true)
                binding.appBar.setLiftOnScrollTargetView(scrollTargets[position]?.getScrollTarget())
                for (i in 0..bottomItemIds.lastIndex) {
                    val badge = if (isRail) binding.railBar.getOrCreateBadge(bottomItemIds[i])
                    else binding.bottomBar.getOrCreateBadge(bottomItemIds[i])
                    badge.isVisible = i == position
                }
            }
        })
        configureNavForOrientation()
    }

    /**
     * Wires the bottom navigation so that tapping a category switches to it, **except** when it
     * is the category already selected — that tap means "scroll back to the top", the behaviour
     * every list page shares (written down as a standing requirement in HANDOFF.md).
     *
     * Called from `onCreate` and from `configureNavForOrientation`, because the latter rebuilds
     * the listener on every configuration change.
     */
    private fun installBottomBarListener() {
        binding.bottomBar.setOnItemSelectedListener { item ->
            binding.viewPager.currentItem = binding.bottomBar.menu.indexOf(item)
            true
        }
        // Tapping the *already selected* category does NOT fire onItemSelected (Material only
        // reports a change of selection); it fires onItemReselected. That is the "take me back
        // to the top" gesture, and it is a standing requirement for every category list page.
        binding.bottomBar.setOnItemReselectedListener {
            scrollCurrentPageToTop()
        }
    }

    /**
     * Scrolls the list of the page the user is currently on back to its first item.
     *
     * Used when a category icon is tapped while that category is already selected: the tap is
     * not a category switch, so it is interpreted as "back to the top". Every list page exposes a
     * [ScrollTarget], so this works for all four tabs without per-page code.
     */
    private fun scrollCurrentPageToTop() {
        val target = scrollTargets.getOrNull(binding.viewPager.currentItem)
            ?.getScrollTarget() ?: return
        target.smoothScrollToPosition(0)
    }

    private fun configureNavForOrientation() {        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape) {
            // Switch to NavigationRailView for tablet-like ergonomics.
            binding.bottomBar.visibility = View.GONE
            binding.railBar.visibility = View.VISIBLE
            // Detach FAB from bottom bar anchor.
            (binding.fabAction.layoutParams as CoordinatorLayout.LayoutParams).apply {
                anchorId = View.NO_ID
                anchorGravity = Gravity.BOTTOM or Gravity.END
            }
            // Immersive nav bar: the rail replaces the bottom bar, so the system
            // navigation bar only wastes space. Use the insets controller instead
            // of the deprecated systemUiVisibility flags — writing those flags
            // directly clobbers the edge-to-edge flags enableEdgeToEdge() set up,
            // which makes the app bar lose its status-bar inset.
            WindowInsetsControllerCompat(window, window.decorView).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.navigationBars())
            }
            binding.railBar.setOnItemSelectedListener { item ->
                binding.viewPager.currentItem = binding.railBar.menu.indexOf(item)
                true
            }
            binding.railBar.setOnItemReselectedListener {
                scrollCurrentPageToTop()
            }
            // Sync selection in case the rail was just revealed.
            val current = binding.viewPager.currentItem
            binding.railBar.selectedItemId = binding.railBar.menu.getItem(current).itemId
        } else {
            binding.railBar.visibility = View.GONE
            binding.bottomBar.visibility = View.VISIBLE
            (binding.fabAction.layoutParams as CoordinatorLayout.LayoutParams).apply {
                anchorId = R.id.bottom_bar
                anchorGravity = Gravity.CENTER_HORIZONTAL
            }
            // Restore the system navigation bar and keep edge-to-edge enabled:
            // the app bar and bottom bar pad themselves from the delivered insets.
            WindowInsetsControllerCompat(window, window.decorView).show(
                WindowInsetsCompat.Type.navigationBars()
            )
            // Same behaviour as the listener installed in onCreate: tapping the category you are
            // already on scrolls its list back to the top. This listener replaces the onCreate
            // one on every configuration change, so both copies must stay in sync.
            installBottomBarListener()
            val current = binding.viewPager.currentItem
            binding.bottomBar.selectedItemId = binding.bottomBar.menu.getItem(current).itemId
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        configureNavForOrientation()
    }

    private var updateProgressDialog: AlertDialog? = null

    private var updateProgressBinding: LayoutProgressBinding? = null

    /**
     * Shows a progress dialog while the update APK is downloaded: a
     * determinate bar plus "percent · speed · downloaded/total" text, fed by
     * [mainViewModel.updateDownloadProgress]. A cancel button aborts the
     * download; the dialog dismisses itself when [downloadingUpdate] flips
     * back to false (finish, failure or cancellation).
     */
    private fun showUpdateDownloadDialog() {
        if (updateProgressDialog?.isShowing == true) return
        val b = LayoutProgressBinding.inflate(layoutInflater)
        b.progressIndicator.isIndeterminate = true
        b.tvCurrentPercent.visibility = View.VISIBLE
        b.tvCurrentPercent.text = R.string.downloading_update.str
        updateProgressBinding = b
        updateProgressDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.has_updates)
            .setView(b.root)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ ->
                mainViewModel.cancelUpdateDownload()
            }
            .create()
        updateProgressDialog?.show()
    }

    private fun renderUpdateDownloadProgress(p: DownloadProgress?) {
        if (p == null) return
        val b = updateProgressBinding ?: return
        if (p.total > 0L) {
            val percent = (p.downloaded * 100 / p.total).toInt()
            b.progressIndicator.isIndeterminate = false
            b.progressIndicator.max = 100
            b.progressIndicator.setProgressCompat(percent, true)
            b.tvCurrentPercent.text = R.string.format_download_progress.format(
                percent,
                Formatter.formatFileSize(this, p.bytesPerSecond),
                Formatter.formatFileSize(this, p.downloaded),
                Formatter.formatFileSize(this, p.total)
            )
        } else {
            // Server hid the content length; stay indeterminate and only show
            // the bytes pulled so far.
            b.progressIndicator.isIndeterminate = true
            b.tvCurrentPercent.text = R.string.format_download_progress_unknown.format(
                Formatter.formatFileSize(this, p.downloaded)
            )
        }
    }

    private fun dismissUpdateDownloadDialog() {
        try { updateProgressDialog?.dismiss() } catch (_: Throwable) {}
        updateProgressDialog = null
        updateProgressBinding = null
    }

    /**
     * Offers to install the freshly downloaded APK through the system package
     * installer. Android 8+ wants the "install unknown apps" permission; if it
     * is missing we send the user to the relevant settings screen first.
     */
    private fun promptInstallUpdate(apk: File) {
        dismissUpdateDownloadDialog()
        if (!apk.exists()) {
            toast(R.string.failed)
            return
        }
        val uri = apk.makeContentUri()
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            makeSimplePromptDialog(
                msg = R.string.prompt_allow_install_unknown,
                positiveAction = {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Throwable) {}
                }
            ).show()
            return
        }
        launchIntentSafely(installIntent)
    }

    @SuppressLint("MissingSuperCall")
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // On old devices, onStart() may be called after onNewIntent(), hence there
        // will be no active observers.
        lifecycleScope.launch {
            lifecycle.withStarted {
                if (intent.action == Intent.ACTION_VIEW && intent.scheme == "content") {
                    mainViewModel.requestImportTask.value = intent
                } else {
                    mainViewModel.onNewIntent.setValueIfObserved(intent.data to EventCenter.fetchTransientValue())
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceController.unbindService()
        // Only tear down the process-wide UI caches when the activity is really
        // going away. On a configuration change (rotation, font size, night mode
        // switch) the activity is recreated immediately afterwards, and clearing
        // these would make the recreated activity resolve colors against
        // released state.
        if (!isChangingConfigurations) {
            DialogStackManager.destroyAll()
            ColorScheme.release()
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun handleImportTask(result: Intent?) {
        if (result == null) return
        // Collect Uris
        val uris = arrayListOf(result.data)
        val clipData = result.clipData
        if (clipData != null) {
            for (i in 0 until clipData.itemCount) {
                uris.add(clipData.getItemAt(i)?.uri)
            }
        }
        val lives = uris.filterNotNull()

        // Old-format files (written by the original app) are no longer loadable
        // as-is, but they *are* convertible. Ask once, up front, rather than
        // failing each file separately with "unsupported".
        val legacy = lives.filter { it.isLegacyTaskFile() }
        val modern = lives.filterNot { it.isLegacyTaskFile() }

        if (legacy.isEmpty()) {
            finishImport(loadTasks(modern), foundLegacy = false)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.legacy_import_title)
            .setMessage(R.string.legacy_import_message)
            .setPositiveButton(R.string.legacy_import_convert) { _, _ ->
                convertAndImport(modern, legacy)
            }
            .setNegativeButton(R.string.legacy_import_skip) { _, _ ->
                // Keep the modern ones; the legacy ones stay untouched on disk.
                finishImport(loadTasks(modern), foundLegacy = true)
            }
            .show()
    }

    /** Plain (already-compatible) import: parse, then show the picker. */
    @OptIn(ExperimentalSerializationApi::class)
    private fun loadTasks(uris: List<Uri>): List<XTask> {
        val tasks = arrayListOf<XTask>()
        for (uri in uris) {
            runCatching {
                contentResolver.openInputStream(uri)?.use {
                    // XTaskJson (ignoreUnknownKeys) rather than a bare Json: files written by
                    // the original app carry fields this build does not declare (e.g. "tid"),
                    // and a strict parser rejects the whole document over them.
                    val dto = XTaskJson.decodeFromStream<XTaskDTO>(it)
                    tasks.add(dto.toXTask(AppletOptionFactory, true))
                }
            }.onFailure {
                runCatching {
                    ZipInputStream(contentResolver.openInputStream(uri)).use { zin ->
                        var entry: ZipEntry? = zin.nextEntry
                        while (entry != null) {
                            val dto = XTaskJson.decodeFromStream<XTaskDTO>(zin)
                            tasks.add(dto.toXTask(AppletOptionFactory, true))
                            entry = zin.nextEntry
                        }
                    }
                }.onFailure { it.logcatStackTrace() }
            }
        }
        return tasks
    }

    /**
     * Converts old-format files to the current format, showing progress.
     *
     * A single task file gets an indeterminate spinner; a bundle (a zip with
     * many entries) gets a determinate bar with an "n/n" counter, because for
     * those the user is genuinely waiting on a batch.
     */
    private fun convertAndImport(modern: List<Uri>, legacy: List<Uri>) {
        val converted = arrayListOf<XTask>()
        var failed = 0
        var skippedSteps = 0
        val progress = ImportProgressDialog(
            this, getString(R.string.legacy_import_converting)
        ).show()

        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                legacy.forEach { uri ->
                    runCatching {
                        contentResolver.openInputStream(uri)?.use { raw ->
                            // Sniff: a zip is a bundle of tasks, anything else is one task.
                            val bytes = raw.readBytes()
                            val entries = sniffLegacyEntries(bytes)
                            withContext(Dispatchers.Main) {
                                if (entries.size > 1) {
                                    progress.switchToDeterminate(entries.size)
                                }
                            }
                            entries.forEachIndexed { index, dtoBytes ->
                                runCatching {
                                    val result = LegacyTaskImporter.convert(
                                        Json.parseToJsonElement(dtoBytes.toString(Charsets.UTF_8))
                                    )
                                    val task = result.task
                                    if (task == null) {
                                        failed++
                                    } else {
                                        converted.add(task)
                                        skippedSteps += result.dropped.size
                                    }
                                }.onFailure {
                                    it.logcatStackTrace()
                                    failed++
                                }
                                withContext(Dispatchers.Main) {
                                    progress.updateProgress(index + 1, entries.size)
                                }
                            }
                        }
                    }.onFailure {
                        // A file we could not even open (revoked permission, bad
                        // archive) must be reported, not silently skipped.
                        it.logcatStackTrace()
                        failed++
                    }
                }
            }
            progress.dismiss()
            finishImport(
                loadTasks(modern) + converted,
                foundLegacy = true, failed = failed, skippedSteps = skippedSteps
            )
        }
    }

    /** Splits legacy bytes into per-task JSON chunks (zip bundle or single file). */
    private fun sniffLegacyEntries(bytes: ByteArray): List<ByteArray> {
        return runCatching {
            val out = arrayListOf<ByteArray>()
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    if (entry.name.endsWith(".xtsk", ignoreCase = true)) {
                        out.add(zin.readBytes())
                    }
                    entry = zin.nextEntry
                }
            }
            if (out.isEmpty()) listOf(bytes) else out
        }.getOrElse { listOf(bytes) }
    }

    private fun finishImport(
        tasks: List<XTask>,
        foundLegacy: Boolean,
        failed: Int = 0,
        skippedSteps: Int = 0,
    ) {
        if (tasks.isEmpty()) {
            toast(
                when {
                    // We did try to convert and every attempt failed: say so,
                    // rather than claiming the format is unsupported.
                    failed > 0 -> getString(R.string.legacy_import_failed, failed)
                    foundLegacy -> R.string.error_legacy_task_format
                    else -> R.string.error_unsupported_file
                }
            )
            return
        }
        if (failed > 0) toast(getString(R.string.legacy_import_failed, failed))
        if (skippedSteps > 0) {
            toast(getString(R.string.legacy_import_steps_skipped, skippedSteps))
        }
        TaskListDialog().setTaskList(tasks).setTitle(R.string.import_tasks.text)
            .show(supportFragmentManager)
    }

    /**
     * Whether [this] points to a task file written by the original app, judged
     * by its display name (falling back to the uri path).
     */
    private fun Uri.isLegacyTaskFile(): Boolean {
        val name = runCatching {
            contentResolver.query(this, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: path.orEmpty()
        return TaskStorage.LEGACY_SUFFIXES.any { name.endsWith(it, ignoreCase = true) }
    }
}