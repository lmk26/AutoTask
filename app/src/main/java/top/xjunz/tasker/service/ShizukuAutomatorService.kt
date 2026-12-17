/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.app.UiAutomationConnection
import android.app.UiAutomationHidden
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.*
import android.system.Os
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.Keep
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.annotation.Anywhere
import top.xjunz.tasker.annotation.Local
import top.xjunz.tasker.annotation.Privileged
import top.xjunz.tasker.bridge.OverlayToastBridge
import top.xjunz.tasker.bridge.PrivilegedUiAutomatorBridge
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.EventDispatcher
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.isPrivilegedProcess
import top.xjunz.tasker.ktx.isAlive
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.task.applet.option.AppletOptionFactory
import top.xjunz.tasker.task.event.A11yEventDispatcher
import top.xjunz.tasker.task.event.MetaEventDispatcher
import top.xjunz.tasker.task.runtime.*
import java.lang.ref.WeakReference
import kotlin.system.exitProcess

/**
 * @see A11yAutomatorService
 */
class ShizukuAutomatorService : IRemoteAutomatorService.Stub, AutomatorService {

    companion object {

        private var instance: WeakReference<ShizukuAutomatorService>? = null

        const val KEY_CONNECTION_ERROR = "bundle.key.CONNECTION_ERROR"

        @Privileged
        fun require(): ShizukuAutomatorService {
            return requireNotNull(instance?.get()) {
                "The ShizukuAutomatorService is not yet started or has dead!"
            }
        }

        @Privileged
        fun get(): ShizukuAutomatorService? {
            return instance?.get()
        }
    }

    private lateinit var uiAutomationHidden: UiAutomationHidden

    private val handlerThread = HandlerThread("ShizukuAutomatorThread")

    private val uiAutomation: UiAutomation by lazy {
        uiAutomationHidden.casted()
    }

    private var startTimestamp: Long = -1

    @Local
    private lateinit var delegate: IRemoteAutomatorService

    override val looper: Looper get() = handlerThread.looper

    override val a11yEventDispatcher by lazy {
        A11yEventDispatcher(looper, uiAutomatorBridge)
    }

    override val overlayToastBridge: OverlayToastBridge by lazy {
        OverlayToastBridge(looper)
    }

    override val residentTaskScheduler = ResidentTaskScheduler(PrivilegedTaskManager)

    override val oneshotTaskScheduler by lazy {
        OneshotTaskScheduler()
    }

    override var wakeLock: PowerManager.WakeLock? = null

    /**
     * Sink installed by the app process to receive this process's log lines
     * (see [TraceFileLog.forwarder]). Null until registerLogSink() is called.
     */
    @Volatile
    private var remoteLogSink: IRemoteLogSink? = null

    /**
     * This constructor will be called by ShizukuServer, keep it!
     */
    @Keep
    @Privileged
    constructor() {
        ensurePrivilegedProcess()
        // This process runs as the shell uid with NO supplementary groups, so
        // opening /sdcard/Android/data/<pkg>/files/trace.log fails with EACCES
        // (the dir is drwxrws--- u0_a387 ext_data_rw and we are not in the
        // ext_data_rw group). Forward every log line to the app process over
        // binder instead; it writes trace.log on our behalf. The sink is
        // installed later via registerLogSink() once the connection is up.
        TraceFileLog.forwarder = { message ->
            try { remoteLogSink?.log(message) } catch (_: Throwable) {}
        }
        logcat("Hello from the remote service! My uid is ${Os.getuid()} and my pid is ${Os.getpid()}")
        // Emit the startup line via logcat only: at this point the app
        // process has not yet pushed the debug-log switch state over the
        // binder (this process defaults to "on"), so writing the file here
        // would leak a line when the user disabled local logging.
        //
        // The version is part of the line on purpose. Without it, telling a `.24`
        // install from a `.25` one had to be inferred from which diagnostic
        // prefixes were *absent* from an export — valid only if the code that
        // emits them actually ran, which is exactly what was in doubt. A running
        // privileged process can outlive an APK update (destroy() only fires on
        // a rebind), so "which build is this process" is a real question, not a
        // formality.
        try {
            logcat(
                "Privileged service started uid=${Os.getuid()} pid=${Os.getpid()} " +
                    "version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) " +
                    "sdk=${Build.VERSION.SDK_INT}"
            )
        } catch (_: Throwable) {}
        handlerThread.isDaemon = false
        handlerThread.start()
        instance = WeakReference(this)
    }

    @Local
    constructor(remote: IRemoteAutomatorService) {
        delegate = remote
    }

    private fun ensurePrivilegedProcess() {
        check(isPrivilegedProcess) {
            "You cannot access Shizuku UiAutomatorBridge from the host process!"
        }
    }

    @Local
    override val isRunning: Boolean get() = delegate.asBinder().isAlive

    @Privileged
    override val uiAutomatorBridge by lazy {
        ensurePrivilegedProcess()
        PrivilegedUiAutomatorBridge(uiAutomation)
    }

    override val eventDispatcher = MetaEventDispatcher()

    @Anywhere
    override fun getStartTimestamp(): Long {
        return if (isPrivilegedProcess) startTimestamp else delegate.startTimestamp
    }

    @Privileged
    override fun getTaskManager(): IRemoteTaskManager {
        return PrivilegedTaskManager.Delegate
    }

    @Privileged
    override fun takeScreenshot(): ByteArray {
        ensurePrivilegedProcess()
        return try {
            logcat("takeScreenshot: entering, uid=${Os.getuid()}")
            val screenshot = uiAutomationHidden.casted<UiAutomation>().takeScreenshot()
            if (screenshot == null) {
                logcat("takeScreenshot: UiAutomation returned null")
                return byteArrayOf()
            }
            logcat("takeScreenshot: got bitmap ${screenshot.width}x${screenshot.height}")
            val out = java.io.ByteArrayOutputStream()
            val ok = screenshot.compress(Bitmap.CompressFormat.PNG, 100, out)
            logcat("takeScreenshot: compress ok=$ok size=${out.size()}")
            if (!ok || out.size() == 0) {
                return byteArrayOf()
            }
            out.toByteArray()
        } catch (t: Throwable) {
            logcat("takeScreenshot: failed - ${t.message}")
            byteArrayOf()
        }
    }

    /**
     * A decompiled code snippet from `TakoStats`. **Praise Rikka**!
     */
    @SuppressLint("BlockedPrivateApi")
    override fun setSystemTypefaceSharedMemory(mem: SharedMemory) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            Typeface::class.java.getDeclaredMethod("setSystemFontMap", SharedMemory::class.java)
                .invoke(null, mem)
        }
    }

    /**
     * Called by the regular app process (whose static receiver hears the
     * Bluetooth ACL-connected broadcast; this privileged process cannot
     * register dynamic receivers nor access Bluetooth services). Dispatches
     * the link as a [top.xjunz.tasker.engine.runtime.Event]
     * through the [SystemEventDispatcher], which drives the resident task
     * schedulers.
     */
    @Privileged
    override fun onBluetoothDeviceConnected(name: String, address: String) {
        ensurePrivilegedProcess()
        top.xjunz.tasker.task.event.BluetoothConnectionCache.onDeviceConnected(name, address)
        val event = top.xjunz.tasker.engine.runtime.Event.obtain(
            top.xjunz.tasker.engine.runtime.Event.EVENT_ON_BLUETOOTH_CONNECTED
        ).apply {
            putExtra(top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME, name)
            putExtra(
                top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS,
                address
            )
        }
        val anyEvent = top.xjunz.tasker.engine.runtime.Event.obtain(
            top.xjunz.tasker.engine.runtime.Event.EVENT_ON_BLUETOOTH_ANY_CONNECTED
        ).apply {
            putExtra(top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME, name)
            putExtra(
                top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS,
                address
            )
        }
        runCatching {
            val dispatcher = eventDispatcher.getEventDispatcher(
                top.xjunz.tasker.task.event.SystemEventDispatcher::class.java
            )
            dispatcher.dispatchEvents(event, anyEvent)
        }.onFailure {
            logcat("onBluetoothDeviceConnected: dispatch failed - ${it.message}")
        }
    }

    @Privileged
    override fun onBluetoothDeviceDisconnected(name: String, address: String) {
        ensurePrivilegedProcess()
        top.xjunz.tasker.task.event.BluetoothConnectionCache.onDeviceDisconnected(name, address)
        val event = top.xjunz.tasker.engine.runtime.Event.obtain(
            top.xjunz.tasker.engine.runtime.Event.EVENT_ON_BLUETOOTH_DISCONNECTED
        ).apply {
            putExtra(top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME, name)
            putExtra(
                top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS,
                address
            )
        }
        val anyEvent = top.xjunz.tasker.engine.runtime.Event.obtain(
            top.xjunz.tasker.engine.runtime.Event.EVENT_ON_BLUETOOTH_ANY_DISCONNECTED
        ).apply {
            putExtra(top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_NAME, name)
            putExtra(
                top.xjunz.tasker.task.event.SystemEventDispatcher.EXTRA_BLUETOOTH_DEVICE_ADDRESS,
                address
            )
        }
        runCatching {
            val dispatcher = eventDispatcher.getEventDispatcher(
                top.xjunz.tasker.task.event.SystemEventDispatcher::class.java
            )
            dispatcher.dispatchEvents(event, anyEvent)
        }.onFailure {
            logcat("onBluetoothDeviceDisconnected: dispatch failed - ${it.message}")
        }
    }

    /**
     * Synchronizes the "write debug logs to local" switch from the app
     * process; this process cannot read the shared preferences itself.
     */
    @Privileged
    override fun setDebugLogEnabled(enabled: Boolean) {
        ensurePrivilegedProcess()
        top.xjunz.shared.trace.TraceFileLog.enabled = enabled
    }

    /**
     * Installs the app process's log sink. This process forwards every log
     * line to it (see the constructor's [TraceFileLog.forwarder]) because it
     * cannot write the app's external files dir (open() returns EACCES: the
     * process has no supplementary groups, so it is not in ext_data_rw).
     */
    @Privileged
    override fun registerLogSink(sink: IRemoteLogSink) {
        ensurePrivilegedProcess()
        remoteLogSink = sink
    }

    /**
     * Synchronizes the shell command timeout from the app process; this
     * process cannot read the shared preferences itself, and the shell action
     * only ever runs here.
     */
    @Privileged
    override fun setShellCommandTimeoutMillis(millis: Long) {
        ensurePrivilegedProcess()
        top.xjunz.tasker.task.applet.action.ShellCommandTimeout.update(millis)
    }

    /**
     * Returns the privileged process's task trace so the app process can
     * attach it to a feedback email (this process cannot read /data/local/tmp).
     */
    @Privileged
    override fun getPrivilegedTraceLog(): ByteArray {
        ensurePrivilegedProcess()
        return runCatching {
            java.io.File("/data/local/tmp/priv_trace.log").readBytes()
        }.getOrNull() ?: ByteArray(0)
    }

    override fun suppressResidentTaskScheduler(suppress: Boolean) {
        if (isAppProcess) {
            delegate.suppressResidentTaskScheduler(suppress)
        } else {
            residentTaskScheduler.isSuppressed = suppress
        }
    }

    override fun getCurrentPackage(): String? {
        if (isAppProcess) {
            return delegate.getCurrentPackage()
        }
        return runCatching {
            uiAutomation.rootInActiveWindow?.packageName?.toString()
        }.getOrNull() ?: runCatching {
            a11yEventDispatcher.getCurrentComponentInfo().packageName
        }.getOrNull()
    }

    override fun onManualTriggerTapped(pkg: String, taskId: Long) {
        logcat("ShizukuAutomatorService: onManualTriggerTapped pkg=$pkg taskId=$taskId appProcess=$isAppProcess")
        if (isAppProcess) {
            delegate.onManualTriggerTapped(pkg, taskId)
        } else {
            val event = top.xjunz.tasker.engine.runtime.Event.obtain(
                top.xjunz.tasker.engine.runtime.Event.EVENT_ON_MANUAL_TRIGGER, pkg
            )
            if (taskId >= 0) {
                event.putExtra(top.xjunz.tasker.engine.runtime.Event.EXTRA_TASK_ID, taskId)
            }
            eventDispatcher.dispatchEvents(event)
        }
    }

    override fun setPremiumContextStoragePath(path: String) {
        PremiumMixin.premiumContextStoragePath = path
    }

    override fun loadPremiumContext() {
        PremiumMixin.loadPremiumFromFileSafely()
    }

    @Privileged
    override fun scheduleOneshotTask(id: Long, callback: ITaskCompletionCallback) {
        oneshotTaskScheduler.scheduleTask(PrivilegedTaskManager.requireTask(id), callback)
    }

    @Local
    override fun scheduleOneshotTask(task: XTask, onCompletion: ITaskCompletionCallback) {
        delegate.scheduleOneshotTask(task.checksum, onCompletion)
    }

    @Privileged
    override fun stopOneshotTask(id: Long) {
        PrivilegedTaskManager.requireTask(id).halt(true)
    }

    @Local
    override fun stopOneshotTask(task: XTask) {
        delegate.stopOneshotTask(task.checksum)
    }

    override fun acquireWakeLock() {
        if (isPrivilegedProcess) {
            super.acquireWakeLock()
        } else {
            delegate.acquireWakeLock()
        }
    }

    override fun releaseWakeLock() {
        if (isPrivilegedProcess) {
            super.releaseWakeLock()
        } else {
            delegate.releaseWakeLock()
        }
    }

    override fun isConnected(): Boolean {
        return startTimestamp != -1L
    }

    override fun connect(acquireWakeLock: Boolean, callback: ResultReceiver) {
        Binder.clearCallingIdentity()
        try {
            uiAutomationHidden = UiAutomationHidden(looper, UiAutomationConnection())
            uiAutomationHidden.connect(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                eventTypes = AccessibilityEvent.TYPES_ALL_MASK
                flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS and
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS.inv()
            }
            Handler(looper).post {
                try {
                    AppletOptionFactory.preloadIfNeeded()
                    prepareWorkerMode(acquireWakeLock)
                    startTimestamp = System.currentTimeMillis()
                    callback.send(0, null)
                } catch (t: Throwable) {
                    t.logcatStackTrace()
                    callback.send(-1, Bundle().apply { putString(KEY_CONNECTION_ERROR, t.stackTraceToString()) })
                }
            }
        } catch (t: Throwable) {
            t.logcatStackTrace()
            callback.send(-1, Bundle().apply { putString(KEY_CONNECTION_ERROR, t.stackTraceToString()) })
        }
    }

    override fun initEventDispatcher() {
        super.initEventDispatcher()
        a11yEventDispatcher.activate(false)
    }

    @Anywhere
    override fun destroy() {
        if (isAppProcess) {
            delegate.destroy()
        } else try {
            eventDispatcher.destroy()
            residentTaskScheduler.shutdown()
            if (::uiAutomationHidden.isInitialized) {
                Binder.clearCallingIdentity()
                uiAutomationHidden.disconnect()
            }
            if (handlerThread.isAlive) {
                handlerThread.quitSafely()
            }
        } catch (t: Throwable) {
            t.logcatStackTrace()
        } finally {
            exitProcess(0)
        }
    }
}