// Copyright (c) 2022 xjunz. All rights reserved.

package top.xjunz.tasker.autostart

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import top.xjunz.tasker.service.OperatingMode
import top.xjunz.tasker.service.controller.RootAutomatorServiceController

// 应用覆盖安装后，若此前正在运行 Root 服务则自动重新拉起
class PackageReplacedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (OperatingMode.CURRENT != OperatingMode.Root) return
        if (!RootAutomatorServiceController.wasRunningBeforeStop) return
        val pendingResult = goAsync()
        RootAutomatorServiceController.bindServiceOnBoot {
            try { pendingResult.finish() } catch (_: Throwable) {}
        }
    }
}