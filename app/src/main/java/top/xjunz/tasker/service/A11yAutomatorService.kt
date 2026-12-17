/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceHidden
import android.accessibilityservice.IAccessibilityServiceClient
import android.app.IUiAutomationConnection
import android.app.UiAutomation
import android.app.UiAutomationHidden
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.InputEvent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.shared.utils.unsupportedOperation
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.bridge.A11yUiAutomatorBridge
import top.xjunz.tasker.bridge.OverlayToastBridge
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.EventDispatcher
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.isTrue
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.event.A11yEventDispatcher
import top.xjunz.tasker.task.event.MetaEventDispatcher
import top.xjunz.tasker.task.inspector.FloatingInspector
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.task.inspector.InspectorViewModel
import top.xjunz.tasker.task.runtime.ITaskCompletionCallback
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.runtime.OneshotTaskScheduler
import top.xjunz.tasker.task.runtime.ResidentTaskScheduler
import top.xjunz.tasker.task.storage.TaskStorage
import top.xjunz.tasker.uiautomator.A11yGestureController
import top.xjunz.tasker.util.ReflectionUtil.requireFieldFromSuperClass
import java.lang.ref.WeakReference

/**
 * @see ShizukuAutomatorService
 *
 * @author xjunz 2022/07/12
 */
class A11yAutomatorService : AccessibilityService(), AutomatorService, IUiAutomationConnection,
    LifecycleOwner, LifecycleEventObserver {

    companion object {

        val LAUNCH_ERROR = MutableLiveData<Throwable?>()

        val RUNNING_STATE = MutableLiveData<Boolean>()

        /**
         * Indicate that the service is served as [FloatingInspector].
         */
        var FLAG_REQUEST_INSPECTOR_MODE: Boolean = false

        private const val MAX_CONNECT_RETRIES = 3

        private val CONNECT_RETRY_DELAYS_MS = longArrayOf(1000L, 2000L, 4000L)

        private var instance: WeakReference<A11yAutomatorService>? = null

        fun get() = instance?.get()

        fun require() = checkNotNull(get()) {
            "The A11yAutomatorService is not yet started or is dead!"
        }
    }

    val isInspectorShown get() = ::inspector.isInitialized && inspector.isShown

    val gestureController by lazy {
        uiAutomatorBridge.gestureController as A11yGestureController
    }

    private val lifecycleRegistry = LifecycleRegistry(this)

    private val uiAutomation: UiAutomation get() = uiAutomationHidden.casted()

    override val residentTaskScheduler = ResidentTaskScheduler(LocalTaskManager)

    override val oneshotTaskScheduler = OneshotTaskScheduler()

    private val componentChangeCallbackForInspector by lazy {
        EventDispatcher.Callback {
            val hit = it.find { event ->
                event.type == Event.EVENT_ON_CONTENT_CHANGED || event.type == Event.EVENT_ON_PACKAGE_ENTERED
            }
            if (hit != null) {
                inspectorViewModel.currentComponent.postValue(
                    ComponentInfoWrapper.wrap(hit.componentInfo)
                )
            }
        }
    }

    override val isRunning get() = RUNNING_STATE.isTrue

    override val uiAutomatorBridge by lazy {
        A11yUiAutomatorBridge(uiAutomation)
    }

    override val looper: Looper get() = mainLooper

    override val eventDispatcher = MetaEventDispatcher()

    override val a11yEventDispatcher: A11yEventDispatcher by lazy {
        A11yEventDispatcher(Looper.getMainLooper(), uiAutomatorBridge)
    }
    override var wakeLock: PowerManager.WakeLock? = null

    private val overlayToastBridgeLazy = lazy {
        OverlayToastBridge(Looper.getMainLooper())
    }

    override val overlayToastBridge: OverlayToastBridge by overlayToastBridgeLazy

    private var startTimestamp: Long = -1

    private var callbacks: AccessibilityServiceHidden.Callbacks? = null

    private val connectRetryHandler by lazy { Handler(mainLooper) }

    private var isDestroyed = false

    lateinit var inspector: FloatingInspector
        private set

    var isInspectorMode = false
        private set

    private lateinit var uiAutomationHidden: UiAutomationHidden

    private lateinit var inspectorViewModel: InspectorViewModel

    fun startListeningComponentChanges() {
        a11yEventDispatcher.addCallback(componentChangeCallbackForInspector)
    }

    private fun stopListeningComponentChanges() {
        a11yEventDispatcher.removeCallback(componentChangeCallbackForInspector)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isDestroyed = false
        val requestInspectorMode = FLAG_REQUEST_INSPECTOR_MODE
        FLAG_REQUEST_INSPECTOR_MODE = false
        logcat(
            "A11yAutomatorService: connected, version=${BuildConfig.VERSION_NAME}" +
                "(${BuildConfig.VERSION_CODE}) sdk=${android.os.Build.VERSION.SDK_INT} " +
                "mode=${OperatingMode.CURRENT} requestInspector=$requestInspectorMode"
        )
        val shouldRunWorker = !requestInspectorMode &&
            OperatingMode.CURRENT == OperatingMode.Accessibility
        initializeService(shouldRunWorker, retryAttempt = 0)
    }

    private fun initializeService(shouldRunWorker: Boolean, retryAttempt: Int) {
        if (isDestroyed) return
        try {
            // In Shizuku mode the accessibility service is only the overlay/bubble
            // context: resident tasks run in the privileged process, so never enter
            // worker mode here (it would double-schedule tasks in the app process).
            isInspectorMode = !shouldRunWorker
            instance = WeakReference(this)

            uiAutomationHidden = UiAutomationHidden(mainLooper, this)
            uiAutomationHidden.connect()

            if (shouldRunWorker) {
                prepareWorkerMode(Preferences.enableWakeLock)
            }
            a11yEventDispatcher.activate(isInspectorMode)

            lifecycleRegistry.addObserver(this)
            lifecycleRegistry.currentState = Lifecycle.State.STARTED

            startTimestamp = System.currentTimeMillis()
            if (shouldRunWorker) {
                ensureTasksLoaded()
            }
        } catch (t: Throwable) {
            t.logcatStackTrace()
            if (retryAttempt < MAX_CONNECT_RETRIES && !isDestroyed) {
                val delayMs = CONNECT_RETRY_DELAYS_MS[retryAttempt]
                logcat("A11yAutomatorService: init failed, retrying in ${delayMs}ms (attempt=${retryAttempt + 1})")
                connectRetryHandler.postDelayed({
                    initializeService(shouldRunWorker, retryAttempt + 1)
                }, delayMs)
            } else {
                // 不在异常时主动 disableSelf()，避免开机早期或瞬时异常导致系统直接关闭无障碍权限
                LAUNCH_ERROR.value = t
            }
        }
    }

    private fun ensureTasksLoaded() {
        if (TaskStorage.storageTaskLoaded) return
        lifecycleScope.launch {
            TaskStorage.loadAllTasks()
        }
    }

    fun destroyFloatingInspector() {
        inspector.dismiss()
        stopListeningComponentChanges()
        // Keep the service running: in Shizuku mode the accessibility service is
        // only the overlay/bubble context, so never disableSelf() nor switch to
        // worker mode (which would double-schedule resident tasks in the app
        // process). Only in worker mode (true A11y mode) resume the scheduler.
        if (!isInspectorMode && serviceController.isServiceRunning) {
            currentService.suppressResidentTaskScheduler(false)
        }
    }

    fun switchToWorkerMode() {
        isInspectorMode = false
        prepareWorkerMode(Preferences.enableWakeLock)
        ensureTasksLoaded()
    }

    fun showFloatingInspector(mode: InspectorMode) {
        if (isInspectorShown) {
            if (inspector.mode != mode) {
                // Collapse first to dodge complex conditions
                inspectorViewModel.isCollapsed.value = true
                inspectorViewModel.currentMode.value = mode
            }
        } else {
            inspectorViewModel = InspectorViewModel()
            inspectorViewModel.currentMode.value = mode
            inspector = FloatingInspector(this, inspectorViewModel)
            inspector.show()
        }
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    override fun suppressResidentTaskScheduler(suppress: Boolean) {
        residentTaskScheduler.isSuppressed = suppress
    }

    override fun getCurrentPackage(): String? {
        return runCatching {
            uiAutomation.rootInActiveWindow?.packageName?.toString()
        }.getOrNull() ?: runCatching {
            a11yEventDispatcher.getCurrentComponentInfo().packageName
        }.getOrNull()
    }

    override fun onManualTriggerTapped(pkg: String, taskId: Long) {
        val event = Event.obtain(Event.EVENT_ON_MANUAL_TRIGGER, pkg)
        if (taskId >= 0) {
            event.putExtra(Event.EXTRA_TASK_ID, taskId)
        }
        eventDispatcher.dispatchEvents(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isInspectorShown) {
            // Recreate the inspector
            inspector.dismiss()
            inspectorViewModel.onConfigurationChanged()
            inspector = FloatingInspector(this, inspectorViewModel)
            inspector.show()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        callbacks?.onAccessibilityEvent(event)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (isInspectorShown && event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK
                || event.keyCode == KeyEvent.KEYCODE_HOME
                || event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            ) {
                inspectorViewModel.recordKeyEvent(event.keyCode)
            }
        }
        return super.onKeyEvent(event)
    }

    override fun scheduleOneshotTask(task: XTask, onCompletion: ITaskCompletionCallback) {
        oneshotTaskScheduler.scheduleTask(task, onCompletion)
    }

    override fun stopOneshotTask(task: XTask) {
        task.halt(true)
    }

    override fun onInterrupt() {

    }

    override fun onDestroy() {
        super.onDestroy()
        isDestroyed = true
        connectRetryHandler.removeCallbacksAndMessages(null)
        eventDispatcher.destroy()
        if (overlayToastBridgeLazy.isInitialized()) {
            overlayToastBridge.destroy()
        }
        residentTaskScheduler.shutdown()
        oneshotTaskScheduler.shutdown()
        LocalTaskManager.clearAllSnapshots()
        if (isInspectorShown) {
            inspector.dismiss()
        }
        if (::uiAutomationHidden.isInitialized) {
            uiAutomationHidden.disconnect()
        }
        instance?.clear()
        // onCreate may have bailed out before the state machine left
        // INITIALIZED (it calls destroy() from its catch block), and
        // LifecycleRegistry rejects the direct INITIALIZED -> DESTROYED
        // transition with an IllegalStateException. Only move the state when
        // it is actually valid; otherwise there is nothing left to tear down.
        val state = lifecycleRegistry.currentState
        if (state != Lifecycle.State.INITIALIZED && state != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
    }

    /**
     * Connect to the [UiAutomation] with limited features in a delicate way. Should take this
     * really carefully. After connected, we can use [UiAutomation.setOnAccessibilityEventListener],
     * [UiAutomation.waitForIdle] and [UiAutomation.executeAndWaitForEvent].
     *
     * This method will be called on [UiAutomationHidden.connect].
     */
    override fun connect(client: IAccessibilityServiceClient, flags: Int) {
        val windowToken: IBinder = requireFieldFromSuperClass("mWindowToken")
        val connectionId: Int = requireFieldFromSuperClass("mConnectionId")
        callbacks = client.requireFieldFromSuperClass("mCallback")
        requireNotNull(callbacks).init(connectionId, windowToken)
    }

    override fun disconnect() {
        // UiAutomation.disconnect() 会在 onDestroy() 时回调此处，切勿调用 disableSelf()，
        // 否则系统重启或重建无障碍服务时会自动注销无障碍权限
        callbacks = null
    }

    override fun destroy() {
        disableSelf()
    }

    override fun getStartTimestamp(): Long {
        return startTimestamp
    }

    override fun setRotation(rotation: Int): Boolean {
        unsupportedOperation()
    }

    override fun takeScreenshot(crop: Rect, rotation: Int): Bitmap {
        unsupportedOperation()
    }

    override fun executeShellCommand(
        command: String?, sink: ParcelFileDescriptor?, source: ParcelFileDescriptor?
    ) {
        unsupportedOperation()
    }

    override fun shutdown() {
        destroy()
    }

    override fun asBinder(): IBinder {
        unsupportedOperation()
    }

    override fun injectInputEvent(event: InputEvent?, sync: Boolean): Boolean {
        unsupportedOperation()
    }

    override fun syncInputTransactions() {
        unsupportedOperation()
    }

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
        if (event == Lifecycle.Event.ON_START) {
            RUNNING_STATE.value = true
        } else if (event == Lifecycle.Event.ON_DESTROY) {
            RUNNING_STATE.value = false
            lifecycleRegistry.removeObserver(this)
        }
    }

    override val lifecycle: Lifecycle get() = lifecycleRegistry
}