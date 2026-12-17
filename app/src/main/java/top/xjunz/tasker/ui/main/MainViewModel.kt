/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.content.Intent
import android.net.Uri
import androidx.activity.viewModels
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.api.ApkDownloader
import top.xjunz.tasker.api.Client
import top.xjunz.tasker.api.DownloadProgress
import top.xjunz.tasker.api.GitHubRelease
import top.xjunz.tasker.api.ReleaseFetchResult
import top.xjunz.tasker.api.toUpdateInfo
import top.xjunz.tasker.app
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.isTrue
import top.xjunz.tasker.ktx.observeTransient
import top.xjunz.tasker.ktx.peekActivity
import top.xjunz.tasker.ktx.setValueIfObserved
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.service.A11yAutomatorService
import top.xjunz.tasker.service.OperatingMode
import top.xjunz.tasker.service.a11yAutomatorService
import top.xjunz.tasker.service.controller.ServiceController
import top.xjunz.tasker.service.isTransientServiceBindingFailure
import top.xjunz.tasker.service.serviceController
import top.xjunz.tasker.task.applet.option.AppletOptionFactory
import top.xjunz.tasker.task.storage.TaskStorage
import java.io.File

/**
 * @author xjunz 2022/07/08
 */
class MainViewModel : ViewModel(), ServiceController.ServiceStateListener {

    companion object {

        /**
         * How many times a transient UiAutomation "already registered" clash is
         * retried before it is reported to the user. See [onError].
         */
        private const val MAX_REGISTRATION_RETRIES = 3

        /**
         * Grace period for the system to drop the previous UiAutomation
         * registration; the clash only needs a moment to clear.
         */
        private const val REGISTRATION_RETRY_DELAY_MILLS = 1200L

        fun LifecycleOwner.peekMainViewModel(): MainViewModel {
            return (peekActivity() as MainActivity).viewModels<MainViewModel>().value
        }
    }

    private val onDialogShown = MutableLiveData<DialogStackManager.StackEntry>()

    private val onDialogDismissed = MutableLiveData<DialogStackManager.StackEntry>()

    private val client = Client()

    val taskNumbers = Array<MutableLiveData<Int>>(3) { MutableLiveData() }

    val appbarHeight = MutableLiveData<Int>()

    val paddingBottom = MutableLiveData<Int>()

    val allTaskLoaded = MutableLiveData<Boolean>()

    val onNewIntent = MutableLiveData<Pair<Uri?, Any?>>()

    val stopServiceConfirmation = MutableLiveData<Boolean>()

    val isServiceRunning = MutableLiveData(false)

    val isServiceBinding = MutableLiveData<Boolean>()

    val serviceBindingError = MutableLiveData<Any?>()

    val operatingMode = MutableLiveData(OperatingMode.CURRENT)

    val checkingForUpdates = MutableLiveData<Boolean>()

    val checkingForUpdatesError = MutableLiveData<String>()

    var showUpdateDialog = true

    /**
     * In-app update download state. [updateDownloadProgress] streams the
     * aggregated multi-thread progress (bytes, total, smoothed speed) while
     * [downloadingUpdate] is true; [updateDownloadedFile] fires once with the
     * finished APK and [updateDownloadError] carries the failure message.
     */
    val downloadingUpdate = MutableLiveData<Boolean>()

    val updateDownloadProgress = MutableLiveData<DownloadProgress>()

    val updateDownloadedFile = MutableLiveData<File>()

    val updateDownloadError = MutableLiveData<String>()

    private var updateDownloadJob: Job? = null

    /**
     * How many automatic reconnect attempts have been spent on a transient
     * UiAutomation registration clash. Reset once the service comes up.
     * Written from the binder callback thread, hence @Volatile.
     */
    @Volatile
    private var registrationConflictRetries = 0

    val requestShareFile = MutableLiveData<File>()

    val requestImportTask = MutableLiveData<Intent>()

    init {
        AppletOptionFactory.preloadIfNeeded()
        if (TaskStorage.storageTaskLoaded) {
            allTaskLoaded.value = true
        } else viewModelScope.launch {
            TaskStorage.loadAllTasks()
            allTaskLoaded.value = true
        }
    }

    fun notifyDialogShown(tag: String?, isFullScreen: Boolean) {
        onDialogShown.value = DialogStackManager.push(
            requireNotNull(tag) { "Tag is null" }, isFullScreen
        )
    }

    fun notifyDialogDismissed() {
        onDialogDismissed.value = DialogStackManager.pop()
    }

    fun doOnDialogShown(
        lifecycleOwner: LifecycleOwner,
        block: (DialogStackManager.StackEntry) -> Unit
    ) {
        lifecycleOwner.observeTransient(onDialogShown, block)
    }

    fun doOnDialogDismissed(
        lifecycleOwner: LifecycleOwner,
        block: (DialogStackManager.StackEntry) -> Unit
    ) {
        lifecycleOwner.observeTransient(onDialogDismissed, block)
    }

    fun setCurrentOperatingMode(mode: OperatingMode) {
        serviceController.removeStateListener()
        Preferences.operatingMode = mode.VALUE
        serviceController.setStateListener(this)
        operatingMode.value = mode
        isServiceRunning.value = serviceController.isServiceRunning
        if (mode == OperatingMode.Accessibility
            && A11yAutomatorService.get()?.isInspectorMode == true
        ) {
            a11yAutomatorService.switchToWorkerMode()
        }
    }

    fun toggleService() {
        if (isServiceRunning.isTrue) {
            serviceController.stopService()
        } else {
            // A manual (re)start earns a fresh budget of automatic retries.
            registrationConflictRetries = 0
            serviceController.bindService()
        }
    }

    /**
     * Resolves the latest release (Gitee first, GitHub fallback) and publishes it
     * to [app.updateInfo] for the dialogs to observe.
     *
     * [forceRefresh] is what the user's "check now" button passes: it skips the
     * normal 30-minute cache so a fresh tap always re-asks the sources, apart
     * from a few-second floor that keeps button mashing off the rate limit. The
     * launch-time check passes false and mostly ends up served from cache.
     */
    fun checkForUpdates(forceRefresh: Boolean = false) {
        viewModelScope.launch {
            checkingForUpdates.setValueIfObserved(true)
            when (val result = runCatching { client.getLatestRelease(forceRefresh) }
                .getOrElse { ReleaseFetchResult.Failure(it.message ?: it.toString()) }) {
                is ReleaseFetchResult.Success -> {
                    val release = result.release
                    val info = release.toUpdateInfo(
                        repositoryPageUrl = result.source.tagPageUrl(release.tagName)
                    )
                    app.updateInfo.value = info
                    if (forceRefresh && !info.hasUpdates()) {
                        toast(R.string.no_updates)
                    }
                    logcat("checkForUpdates: remote=${release.tagName} local=${BuildConfig.VERSION_NAME} source=${result.source.label} cached=${result.fromCache}")
                }
                is ReleaseFetchResult.Empty -> {
                    app.updateInfo.value = GitHubRelease(tagName = BuildConfig.VERSION_NAME).toUpdateInfo()
                    if (forceRefresh) {
                        toast(R.string.no_updates)
                    }
                    logcat("checkForUpdates: no release published yet")
                }
                is ReleaseFetchResult.Failure -> {
                    // Both sources failed: surface the reason. Never set
                    // updateInfo, because an empty/stale UpdateInfo would make
                    // the UI claim "already up to date".
                    logcat("checkForUpdates failed: ${result.reason}")
                    checkingForUpdatesError.setValueIfObserved(result.reason)
                }
            }
            checkingForUpdates.setValueIfObserved(false)
        }
    }

    /**
     * Downloads the APK for the current device ABI straight into the app cache
     * using [ApkDownloader] (parallel range requests + throttled progress),
     * and hands the finished file to the caller over [updateDownloadedFile].
     * The asset is already the ABI-matching one selected by [toUpdateInfo].
     */
    fun downloadUpdate(url: String) {
        if (url.isBlank()) {
            updateDownloadError.setValueIfObserved("empty download url")
            return
        }
        if (updateDownloadJob?.isActive == true) return
        updateDownloadJob = viewModelScope.launch {
            downloadingUpdate.setValueIfObserved(true)
            runCatching {
                val target = File(app.cacheDir, "update/AutoTask-update.apk")
                target.parentFile?.mkdirs()
                if (target.exists()) target.delete()
                ApkDownloader.download(url, target) { progress ->
                    // Emitted from part threads at ~5Hz; postValue is the
                    // correct (and only safe) variant here.
                    updateDownloadProgress.postValue(progress)
                }
                target
            }.onSuccess {
                updateDownloadedFile.setValueIfObserved(it)
            }.onFailure {
                if (it is CancellationException) throw it
                logcat("downloadUpdate failed: $it")
                // Timeout / network exceptions embed the whole signed redirect
                // URL (hundreds of chars); show the user a short reason instead.
                val reason = when {
                    it is java.io.IOException || it is TimeoutCancellationException
                        -> it.message?.substringBefore(" [url=")?.take(80) ?: it.javaClass.simpleName
                    else -> it.message ?: it.toString()
                }
                updateDownloadError.setValueIfObserved(reason)
            }
            downloadingUpdate.setValueIfObserved(false)
        }
    }

    /**
     * Cancels a running update download and cleans the partial file up. The
     * dialog observes [downloadingUpdate] turning false to dismiss itself.
     */
    fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        downloadingUpdate.setValueIfObserved(false)
        viewModelScope.launch(Dispatchers.IO) {
            try { File(app.cacheDir, "update/AutoTask-update.apk").delete() } catch (_: Throwable) {}
        }
    }

    override fun onStartBinding() {
        isServiceBinding.postValue(true)
    }

    override fun onError(t: Any?) {
        isServiceBinding.postValue(false)
        isServiceRunning.postValue(false)
        // Right after an upgrade the first bind reliably fails once: Shizuku
        // drops the old service record ("version code not matched") and the new
        // process has not published its binder yet, so we get either a dead
        // binder or a still-registered UiAutomation. Both clear on the next
        // attempt — retry a few times instead of alarming the user. A real
        // conflict with another automation app keeps failing and then falls
        // through to the dedicated hint.
        if (t.isTransientServiceBindingFailure() && registrationConflictRetries < MAX_REGISTRATION_RETRIES) {
            registrationConflictRetries++
            logcat("onError: transient bind failure, retry ${registrationConflictRetries}/$MAX_REGISTRATION_RETRIES ($t)")
            viewModelScope.launch {
                delay(REGISTRATION_RETRY_DELAY_MILLS)
                serviceController.bindService()
            }
            return
        }
        serviceBindingError.postValue(t)
    }

    override fun onServiceStarted() {
        isServiceBinding.postValue(false)
        isServiceRunning.postValue(true)
        registrationConflictRetries = 0
    }

    override fun onServiceDisconnected() {
        isServiceRunning.postValue(false)
    }

    fun <V> doOnRouted(
        lifecycleOwner: LifecycleOwner,
        host: String,
        block: (V) -> Unit
    ) {
        lifecycleOwner.observeTransient(onNewIntent) {
            if (it.first?.host == host) {
                block(it.second!!.casted())
            }
        }
    }

    fun doOnRouted(
        lifecycleOwner: LifecycleOwner,
        host: String,
        block: () -> Unit
    ) {
        lifecycleOwner.observeTransient(onNewIntent) {
            if (it.first?.host == host) {
                block()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        client.close()
    }
}