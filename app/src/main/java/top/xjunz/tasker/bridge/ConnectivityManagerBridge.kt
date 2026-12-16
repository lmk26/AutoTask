/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import top.xjunz.shared.trace.logcatStackTrace

/**
 * @author xjunz 2023/10/13
 */
object ConnectivityManagerBridge {

    private val cm by lazy {
        ContextBridge.getContext().getSystemService(ConnectivityManager::class.java)
    }

    private val wm: WifiManager by lazy {
        ContextBridge.getContext().getSystemService(WifiManager::class.java)
    }

    /**
     * The SSID of the WiFi network the device is attached to, or `null` when it cannot be
     * determined.
     *
     * Since Android 10 (API 29) `WifiInfo.getSSID()` returns the *literal string*
     * `"<unknown ssid>"` — not `null` — when the caller lacks `ACCESS_FINE_LOCATION`
     * (or the location switch is off). This app deliberately does not request that permission,
     * so the sentinel is hit on every call. It must be normalized to `null` here, otherwise
     * 「是否WiFi网络」-style predicates and 「断开连接的WIFI名称」 get polluted by a constant
     * that always looks like "connected".
     *
     * Note that this value is *decorative*: whether WiFi is connected is decided by
     * `NetworkCapabilities.hasTransport(TRANSPORT_WIFI)` everywhere it matters, so a `null` here
     * never prevents a disconnect event from being produced.
     */
    @Suppress("DEPRECATION")
    fun getCurrentConnectedWifiSSID(): String? {
        val raw = runCatching {
            wm.connectionInfo?.ssid?.trim('"')
        }.onFailure {
            it.logcatStackTrace()
        }.getOrNull()
        return raw?.takeUnless { it.isBlank() || it == WifiManager.UNKNOWN_SSID }
    }

    val isNetworkAvailable: Boolean get() = cm.activeNetwork != null

    private fun getActiveNetworkCapabilities(): NetworkCapabilities? {
        val network = cm.activeNetwork ?: return null
        return cm.getNetworkCapabilities(network)
    }

    val isWifi: Boolean
        get() {
            return getActiveNetworkCapabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                ?: false
        }

    val isCellular: Boolean
        get() {
            return getActiveNetworkCapabilities()?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                ?: false
        }

}