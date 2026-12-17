/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service.controller

import android.annotation.SuppressLint
import android.content.ComponentName
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.ResultReceiver
import android.os.SharedMemory
import kotlinx.coroutines.runBlocking
import rikka.shizuku.Shizuku
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.engine.dto.toDTO
import top.xjunz.tasker.ktx.whenAlive
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.IRemoteAutomatorService
import top.xjunz.tasker.service.IRemoteLogSink
import top.xjunz.tasker.service.ShizukuAutomatorService
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.storage.TaskStorage


/**
 * @author xjunz 2021/6/26
 */
object ShizukuAutomatorServiceController : ShizukuServiceController<ShizukuAutomatorService>() {

    override val tag = "ShizukuAutomatorService"

    private const val SERVICE_NAME_SUFFIX = "service"

    override var service: ShizukuAutomatorService? = null

    var remoteService: IRemoteAutomatorService? = null

    override val userServiceStandaloneProcessArgs: Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(BuildConfig.APPLICATION_ID, ShizukuAutomatorService::class.java.name)
        ).processNameSuffix(SERVICE_NAME_SUFFIX).debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    override fun onServiceConnected(remote: IInterface) {
        remote as IRemoteAutomatorService
        if (remote.isConnected) {
            doFinally(remote)
        } else {
            remote.connect(Preferences.enableWakeLock, object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (resultCode < 0) {
                        listener?.onError(resultData?.getString(ShizukuAutomatorService.KEY_CONNECTION_ERROR))
                        remote.destroy()
                    } else {
                        try {
                            remote.setPremiumContextStoragePath(PremiumMixin.premiumContextStoragePath)
                            remote.loadPremiumContext()
                            if (Build.VERSION.SDK_INT >= 31) {
                                val field =
                                    Typeface::class.java.getDeclaredField("sSystemFontMapSharedMemory")
                                field.isAccessible = true
                                remote.setSystemTypefaceSharedMemory(field.get(null) as SharedMemory)
                            }
                            doFinally(remote)
                        } catch (e: Throwable) {
                            listener?.onError(e)
                            remote.destroy()
                        }
                    }
                }
            })
        }
    }

    private fun doFinally(remote: IRemoteAutomatorService) {
        val rtm = remote.taskManager
        if (!TaskStorage.storageTaskLoaded) {
            runBlocking {
                TaskStorage.loadAllTasks()
            }
        }
        LocalTaskManager.setRemotePeer(rtm)
        if (!rtm.isInitialized) {
            rtm.initialize(LocalTaskManager.getEnabledResidentTasks().map { it.toDTO() })
        }
        remoteService = remote
        service = ShizukuAutomatorService(remote)
        // Push the log switch state to the privileged process; it starts
        // with logging enabled and cannot read the shared preferences.
        runCatching {
            remote.setDebugLogEnabled(Preferences.enableDebugLog)
        }
        // Push the shell command timeout for the same reason: the shell action
        // only runs in the privileged process, which cannot read the shared
        // preferences.
        runCatching {
            remote.setShellCommandTimeoutMillis(Preferences.shellCommandTimeoutMillis.toLong())
        }
        // Install a log sink so the privileged process can forward its log
        // lines to us; it cannot write the app's external files dir (EACCES),
        // so we write trace.log on its behalf.
        runCatching {
            remote.registerLogSink(object : IRemoteLogSink.Stub() {
                override fun log(message: String?) {
                    if (message != null) top.xjunz.shared.trace.TraceFileLog.log(message)
                }
            })
        }
        listener?.onServiceStarted()
    }

    override fun stopService() {
        super.stopService()
        service = null
    }

    override fun asInterface(binder: IBinder): IRemoteAutomatorService {
        return IRemoteAutomatorService.Stub.asInterface(binder)
    }

    override val startTimestamp: Long
        get() {
            return service?.whenAlive {
                it.startTimestamp
            } ?: -1L
        }
}