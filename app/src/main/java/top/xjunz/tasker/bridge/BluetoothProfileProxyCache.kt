/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.SparseArray
import top.xjunz.shared.trace.logcat

/**
 * `BluetoothProfile` 代理的小型缓存。
 *
 * `BluetoothAdapter.getProfileProxy` 是**异步**的：注册监听后要等
 * `onServiceConnected` 才拿得到代理，第一次查询几乎必然拿到空。
 *
 * **这正是旧代码第二个「空集合不可信」的来源**：`getConnectedDevices()` 在代理未就绪时
 * 返回空列表，而调用方无法区分「代理没就绪」和「代理就绪但一台都没连」，于是把
 * 前者当成后者。现在 [getConnectedDevices] 的返回值区分这两种情况
 * （[ProfileDevices.Empty]），调用方据此决定这份「空」能不能算证据。
 *
 * 代理对象不需要主动关闭：它跟着进程活，`BluetoothAdapter` 的代理计数由平台管理。
 *
 * @author xjunz 2024/11/10
 */
internal object BluetoothProfileProxyCache {

    /**
     * 一次代理查询的结果。
     *
     * 三态的意义与 [BluetoothLinkDecision.QueryResult] 相同：**「代理没就绪」不许被
     * 降级成「确认没连」**。
     */
    sealed class ProfileDevices {

        /** 代理已就绪，这是它的真实答案（可能是空表，空表是可信的）。 */
        data class Known(val devices: List<BluetoothDevice>) : ProfileDevices()

        /** 代理还没就绪 / 注册失败 / 查询抛异常：**没有答案**，不是「空」。 */
        data class Unavailable(val reason: String) : ProfileDevices()
    }

    private val proxies = SparseArray<BluetoothProfile>()

    /** 已经为哪些 profile 发起过注册（`getProfileProxy` 只能注册一次，重复注册返回 false）。 */
    private val requested = SparseArray<Boolean>()

    private val listener = object : BluetoothProfile.ServiceListener {

        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            synchronized(proxies) { proxies.put(profile, proxy) }
        }

        override fun onServiceDisconnected(profile: Int) {
            synchronized(proxies) { proxies.remove(profile) }
            synchronized(requested) { requested.remove(profile) }
        }
    }

    /**
     * 取某个 profile 上已连接设备的快照。
     *
     * @return [ProfileDevices.Known]（含「确实为空」）或 [ProfileDevices.Unavailable]。
     *         **空表再也不代表「代理没就绪」**，两者在类型层面就分开了。
     */
    fun getConnectedDevices(context: Context, profile: Int): ProfileDevices {
        ensureProxy(context, profile)
        val proxy = synchronized(proxies) { proxies.get(profile) }
            ?: return ProfileDevices.Unavailable("proxy($profile) not ready yet")
        return runCatching { proxy.connectedDevices }.fold(
            onSuccess = { ProfileDevices.Known(it ?: emptyList()) },
            onFailure = {
                logcat("BluetoothProfileProxyCache: connectedDevices($profile) failed - ${it.message}")
                ProfileDevices.Unavailable("connectedDevices($profile) threw ${it.message}")
            }
        )
    }

    private fun ensureProxy(context: Context, profile: Int) {
        synchronized(requested) {
            if (requested.get(profile) == true) return
            requested.put(profile, true)
        }
        runCatching {
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager ?: return
            val adapter: BluetoothAdapter = manager.adapter ?: return
            adapter.getProfileProxy(context, listener, profile)
        }.onFailure {
            logcat("BluetoothProfileProxyCache: getProfileProxy($profile) failed - ${it.message}")
            synchronized(requested) { requested.remove(profile) }
        }
    }
}
