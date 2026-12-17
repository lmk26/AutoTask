// Copyright (c) 2022 xjunz. All rights reserved.

package top.xjunz.tasker.service.controller

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.xjunz.shared.utils.runtimeException
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.app
import top.xjunz.tasker.ktx.whenAlive
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.IRemoteAutomatorService
import top.xjunz.tasker.service.RootAutomatorDaemonService
import top.xjunz.tasker.service.ShizukuAutomatorService
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

// Root 权限未授予时抛出的异常
class RootPermissionDeniedException : RuntimeException("Root permission denied")

// 通过 libsu RootService 守护进程管理特权自动化服务
object RootAutomatorServiceController : ServiceController<ShizukuAutomatorService>() {

    private const val TAG = "RootAutomatorService"
    private const val BINDING_SERVICE_TIMEOUT_MILLIS = 10_000L
    private const val KEY_ROOT_DAEMON_STARTED = "root_daemon_started"

    override var service: ShizukuAutomatorService? = null

    var remoteService: IRemoteAutomatorService? = null

    private var bindingJob: Job? = null

    @Volatile
    private var isBound = false

    @Volatile
    private var isConnecting = false

    @Volatile
    private var pendingBootCallback: (() -> Unit)? = null

    val wasRunningBeforeStop: Boolean
        get() = rootDaemonStarted

    private var rootDaemonStarted: Boolean
        get() = app.sharedPrefsOf("root_service").getBoolean(KEY_ROOT_DAEMON_STARTED, false)
        set(value) {
            app.sharedPrefsOf("root_service").edit().putBoolean(KEY_ROOT_DAEMON_STARTED, value).apply()
        }

    private val daemonIntent: Intent
        get() = Intent(app, RootAutomatorDaemonService::class.java)
            .addCategory(RootService.CATEGORY_DAEMON_MODE)

    private val deathRecipient: IBinder.DeathRecipient by lazy {
        IBinder.DeathRecipient {
            Log.w(TAG, "The remote root service is dead!")
            remoteService?.asBinder()?.unlinkToDeath(deathRecipient, 0)
            remoteService = null
            service = null
            isBound = false
            listener?.onServiceDisconnected()
        }
    }

    private fun finishBootCallback() {
        val cb = pendingBootCallback
        pendingBootCallback = null
        cb?.invoke()
    }

    private val rootServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, ibinder: IBinder?) {
            Log.i(TAG, "onServiceConnected: binder=${ibinder != null}")
            try {
                bindingJob?.cancel()
                if (ibinder == null || !ibinder.pingBinder()) {
                    isConnecting = false
                    runtimeException("Got an invalid root binder!")
                } else {
                    isBound = true
                    isConnecting = true
                    ibinder.linkToDeath(deathRecipient, 0)
                    val remote = IRemoteAutomatorService.Stub.asInterface(ibinder)
                    PrivilegedAutomatorBinderHelper.initializeRemote(
                        remote = remote,
                        onError = {
                            Log.w(TAG, "initializeRemote onError: $it")
                            isConnecting = false
                            listener?.onError(it)
                            finishBootCallback()
                        },
                        onReady = { localProxy ->
                            Log.i(TAG, "initializeRemote onReady")
                            bindingJob?.cancel()
                            isConnecting = false
                            remoteService = remote
                            service = localProxy
                            rootDaemonStarted = true
                            listener?.onServiceStarted()
                            finishBootCallback()
                        }
                    )
                }
            } catch (t: Throwable) {
                isConnecting = false
                listener?.onError(t)
                finishBootCallback()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "onServiceDisconnected")
            isBound = false
            isConnecting = false
            remoteService = null
            service = null
            listener?.onServiceDisconnected()
        }
    }

    fun bindServiceOnBoot(onDone: (() -> Unit)? = null) {
        PremiumMixin.loadPremiumFromFileSafely()
        if (PremiumMixin.isPremiumActive) {
            pendingBootCallback = onDone
            bindServiceInternal(silent = true)
        } else {
            onDone?.invoke()
        }
    }

    override fun bindService() {
        bindServiceInternal(silent = false)
    }

    private fun bindServiceInternal(silent: Boolean) {
        if (isServiceRunning) {
            listener?.onServiceStarted()
            finishBootCallback()
            return
        }
        if (bindingJob?.isActive == true || isConnecting) {
            Log.i(TAG, "bindService skipped: already binding or connecting")
            return
        }
        listener?.onStartBinding()
        bindingJob = launch(Dispatchers.IO) {
            try {
                // 关闭已缓存的非 Root Shell，避免授权后重试仍读取旧缓存
                Shell.getCachedShell()?.let { cached ->
                    if (!cached.isRoot) {
                        try { cached.close() } catch (_: Throwable) {}
                    }
                }
                val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
                if (!isRoot) {
                    if (!silent) listener?.onError(RootPermissionDeniedException())
                    finishBootCallback()
                    return@launch
                }
                Log.i(TAG, "calling RootService.bind (silent=$silent)")
                withContext(Dispatchers.Main) {
                    RootService.bind(daemonIntent, rootServiceConnection)
                }
                // 立即释放广播队列，避免阻塞 libsu 通过广播回传 Binder
                finishBootCallback()
                delay(BINDING_SERVICE_TIMEOUT_MILLIS)
                if (isServiceRunning) {
                    listener?.onServiceStarted()
                    finishBootCallback()
                    return@launch
                }
                if (isConnecting) {
                    Log.i(TAG, "timeout reached while connecting, waiting for initializeRemote")
                    return@launch
                }
                Log.w(TAG, "RootService.bind timed out (silent=$silent)")
                if (!silent) listener?.onError(TimeoutException())
                finishBootCallback()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!silent) listener?.onError(t)
                finishBootCallback()
            }
        }
        bindingJob?.invokeOnCompletion {
            bindingJob = null
        }
    }

    override fun bindExistingServiceIfExists() {
        if (isServiceRunning) {
            listener?.onServiceStarted()
            return
        }
        if (bindingJob?.isActive == true || isConnecting) return
        if (!rootDaemonStarted) return
        launch(Dispatchers.IO) {
            val isRoot = runCatching { Shell.getShell().isRoot }.getOrDefault(false)
            if (!isRoot) return@launch
            val daemonAlive = runCatching {
                val res = Shell.cmd("pgrep -f \"${BuildConfig.APPLICATION_ID}:root\"").exec()
                res.isSuccess && res.out.any { it.trim().isNotEmpty() }
            }.getOrDefault(false)
            if (daemonAlive) {
                withContext(Dispatchers.Main) {
                    bindServiceInternal(silent = true)
                }
            }
        }
    }

    override fun syncStatus() {
        if (isServiceRunning) {
            listener?.onServiceStarted()
        }
    }

    override fun stopService() {
        bindingJob?.cancel()
        isConnecting = false
        rootDaemonStarted = false
        val remote = remoteService
        remoteService = null
        service = null
        try {
            remote?.asBinder()?.unlinkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {}
        try {
            remote?.destroy()
        } catch (_: Throwable) {}
        launch(Dispatchers.Main) {
            if (isBound) {
                try { RootService.unbind(rootServiceConnection) } catch (_: Throwable) {}
                isBound = false
            }
            try { RootService.stop(daemonIntent) } catch (_: Throwable) {}
            listener?.onServiceDisconnected()
        }
    }

    override fun unbindService() {
        removeStateListener()
        try {
            remoteService?.asBinder()?.unlinkToDeath(deathRecipient, 0)
        } catch (_: Throwable) {}
        if (isBound) {
            launch(Dispatchers.Main) {
                try { RootService.unbind(rootServiceConnection) } catch (_: Throwable) {}
                isBound = false
            }
        }
    }

    override val isServiceRunning: Boolean
        get() = remoteService?.asBinder()?.pingBinder() == true

    override val startTimestamp: Long
        get() = service?.whenAlive { it.startTimestamp } ?: -1L
}