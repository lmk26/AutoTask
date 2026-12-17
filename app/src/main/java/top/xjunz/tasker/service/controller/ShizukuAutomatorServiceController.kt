/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service.controller

import android.content.ComponentName
import android.os.IBinder
import android.os.IInterface
import rikka.shizuku.Shizuku
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.ktx.whenAlive
import top.xjunz.tasker.service.IRemoteAutomatorService
import top.xjunz.tasker.service.ShizukuAutomatorService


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

    override fun onServiceConnected(remote: IInterface) {
        remote as IRemoteAutomatorService
        PrivilegedAutomatorBinderHelper.initializeRemote(
            remote = remote,
            onError = { listener?.onError(it) },
            onReady = { localProxy ->
                remoteService = remote
                service = localProxy
                listener?.onServiceStarted()
            }
        )
    }

    override fun stopService() {
        super.stopService()
        remoteService = null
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