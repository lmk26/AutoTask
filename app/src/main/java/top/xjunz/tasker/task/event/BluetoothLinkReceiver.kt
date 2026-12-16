/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import top.xjunz.shared.trace.logcat

/**
 * Listens for the Bluetooth ACL-connected broadcast in the regular app
 * process (the privileged automation process cannot register dynamic
 * receivers and its Bluetooth service access fails), then forwards the
 * device over the existing Shizuku binder to the automation process, which
 * dispatches it as a task event. Falls back to a marker file in the shared
 * external dir when the binder is not yet connected.
 */
class BluetoothLinkReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val disconnected = intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED
        if (!disconnected && intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
        val address = device?.address ?: return
        val name = runCatching { device.name }.getOrNull() ?: ""
        logcat("BluetoothLinkReceiver: ${if (disconnected) "unlinked" else "linked"} $name ($address)")
        val remote = top.xjunz.tasker.service.controller.ShizukuAutomatorServiceController.remoteService
        if (remote != null) {
            runCatching {
                if (disconnected) {
                    remote.onBluetoothDeviceDisconnected(name, address)
                } else {
                    remote.onBluetoothDeviceConnected(name, address)
                }
            }.onFailure {
                logcat("BluetoothLinkReceiver: binder call failed - ${it.message}")
            }
        } else {
            runCatching {
                val file = java.io.File(context.getExternalFilesDir(null), "bt_link.txt")
                file.parentFile?.mkdirs()
                val tmp = java.io.File(file.parentFile, "bt_link.tmp")
                tmp.writeText("$name|$address|${if (disconnected) 0 else 1}\n")
                tmp.renameTo(file)
            }.onFailure {
                logcat("BluetoothLinkReceiver: fallback write failed - ${it.message}")
            }
        }
    }
}