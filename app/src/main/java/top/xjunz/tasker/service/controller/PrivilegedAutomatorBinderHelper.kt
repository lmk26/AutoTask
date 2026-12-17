// Copyright (c) 2022 xjunz. All rights reserved.

package top.xjunz.tasker.service.controller

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SharedMemory
import kotlinx.coroutines.runBlocking
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.engine.dto.toDTO
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.IRemoteAutomatorService
import top.xjunz.tasker.service.IRemoteLogSink
import top.xjunz.tasker.service.ShizukuAutomatorService
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.storage.TaskStorage

// Shizuku 与 Root 特权模式共用的远程服务初始化与配置同步工具
internal object PrivilegedAutomatorBinderHelper {

    @SuppressLint("BlockedPrivateApi", "PrivateApi")
    fun initializeRemote(
        remote: IRemoteAutomatorService,
        onError: (Any?) -> Unit,
        onReady: (ShizukuAutomatorService) -> Unit
    ) {
        if (remote.isConnected) {
            finalizeConnection(remote, onReady)
        } else {
            remote.connect(Preferences.enableWakeLock, object : ResultReceiver(null) {
                override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                    if (resultCode < 0) {
                        onError(resultData?.getString(ShizukuAutomatorService.KEY_CONNECTION_ERROR))
                        try { remote.destroy() } catch (_: Throwable) {}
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
                            finalizeConnection(remote, onReady)
                        } catch (e: Throwable) {
                            onError(e)
                            try { remote.destroy() } catch (_: Throwable) {}
                        }
                    }
                }
            })
        }
    }

    private fun finalizeConnection(
        remote: IRemoteAutomatorService,
        onReady: (ShizukuAutomatorService) -> Unit
    ) {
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
        // 同步调试日志开关到特权进程
        try {
            remote.setDebugLogEnabled(Preferences.enableDebugLog)
        } catch (_: Throwable) {}
        // 同步 Shell 命令超时时间到特权进程
        try {
            remote.setShellCommandTimeoutMillis(Preferences.shellCommandTimeoutMillis.toLong())
        } catch (_: Throwable) {}
        // 注册日志转发回调，由主进程写入 trace.log
        try {
            remote.registerLogSink(object : IRemoteLogSink.Stub() {
                override fun log(message: String?) {
                    if (message != null) TraceFileLog.log(message)
                }
            })
        } catch (_: Throwable) {}
        onReady(ShizukuAutomatorService(remote))
    }
}