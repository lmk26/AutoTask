/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.SparseArray
import top.xjunz.shared.trace.logcatStackTrace

/**
 * 连接状态（蓝牙）读取桥接。
 *
 * 说明：Android 12 起查询蓝牙状态需要 BLUETOOTH_CONNECT 运行时权限，未授权时这里的
 * 所有查询都会安全降级为空结果，不会抛异常打断任务执行。
 *
 * @author xjunz
 */
object BluetoothManagerBridge {

    /**
     * 只监听能够代表“已连接某台设备”的 profile。
     */
    private val monitoredProfiles = intArrayOf(
        BluetoothProfile.HEADSET,
        BluetoothProfile.A2DP,
        BluetoothProfile.GATT
    )

    private val context: Context get() = ContextBridge.getContext()

    private val bluetoothManager: BluetoothManager? by lazy {
        runCatching {
            context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        }.onFailure {
            it.logcatStackTrace()
        }.getOrNull()
    }

    private val adapter: BluetoothAdapter? by lazy {
        runCatching {
            bluetoothManager?.adapter
        }.onFailure {
            it.logcatStackTrace()
        }.getOrNull()
    }

    private val proxies = SparseArray<BluetoothProfile>()

    @Volatile
    private var proxiesRequested = false

    private val serviceListener = object : BluetoothProfile.ServiceListener {

        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            proxies.put(profile, proxy)
        }

        override fun onServiceDisconnected(profile: Int) {
            proxies.remove(profile)
        }
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * 建立 profile 代理。代理连接是异步的，这里只保证发起一次，结果随后被缓存。
     */
    private fun ensureProxies() {
        if (proxiesRequested) return
        proxiesRequested = true
        runCatching {
            val adapter = adapter ?: return
            monitoredProfiles.forEach {
                adapter.getProfileProxy(context, serviceListener, it)
            }
        }.onFailure {
            it.logcatStackTrace()
        }
    }

    /**
     * 蓝牙开关是否打开。
     */
    val isBluetoothEnabled: Boolean
        get() {
            if (!hasConnectPermission()) return false
            return runCatching {
                adapter?.isEnabled == true
            }.onFailure {
                it.logcatStackTrace()
            }.getOrDefault(false)
        }

    /**
     * 当前处于连接状态的蓝牙设备（可能有多台）。
     */
    fun getConnectedDevices(): List<BluetoothDevice> {
        if (!hasConnectPermission()) return emptyList()
        ensureProxies()
        return runCatching {
            val devices = mutableListOf<BluetoothDevice>()
            for (i in 0 until proxies.size()) {
                proxies.valueAt(i)?.connectedDevices?.forEach { device ->
                    if (devices.none { it.address == device.address }) {
                        devices.add(device)
                    }
                }
            }
            devices
        }.onFailure {
            it.logcatStackTrace()
        }.getOrDefault(emptyList())
    }

    /**
     * 当前已连接蓝牙设备的名称。名称不可读时退化为 MAC 地址。
     */
    fun getConnectedDeviceNames(): List<String> {
        return getConnectedDevices().mapNotNull { device ->
            runCatching {
                device.name ?: device.address
            }.getOrNull()
        }
    }

    /**
     * 是否有任意蓝牙设备处于连接状态。
     */
    val isBluetoothConnected: Boolean
        get() {
            if (!hasConnectPermission()) return false
            if (!isBluetoothEnabled) return false
            if (getConnectedDevices().isNotEmpty()) return true
            // 代理尚未就绪时，退化为查询 profile 的连接状态。
            return runCatching {
                val adapter = adapter ?: return false
                monitoredProfiles.any {
                    adapter.getProfileConnectionState(it) == BluetoothProfile.STATE_CONNECTED
                }
            }.onFailure {
                it.logcatStackTrace()
            }.getOrDefault(false)
        }

    /**
     * 优先级最高的已连接蓝牙设备名称（通常是最近连接的那一台）。
     */
    fun getPrimaryConnectedDeviceName(): String? {
        return getConnectedDeviceNames().firstOrNull()
    }
}
