// Copyright (c) 2022 xjunz. All rights reserved.

package top.xjunz.tasker.service

import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService
import org.lsposed.hiddenapibypass.HiddenApiBypass

// 在 libsu 管理的独立 Root 守护进程中托管 ShizukuAutomatorService
class RootAutomatorDaemonService : RootService() {

    private var automatorService: ShizukuAutomatorService? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (_: Throwable) {}
        }
    }

    override fun onBind(intent: Intent): IBinder {
        return getOrCreateService()
    }

    override fun onRebind(intent: Intent) {
        getOrCreateService()
    }

    override fun onUnbind(intent: Intent): Boolean {
        // 返回 true 使守护进程在解绑后继续常驻
        return true
    }

    private fun getOrCreateService(): ShizukuAutomatorService {
        return automatorService ?: ShizukuAutomatorService().also {
            automatorService = it
        }
    }
}