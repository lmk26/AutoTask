/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.bridge.ConnectivityManagerBridge
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.EventDispatcher

/**
 * Produces the network-related events: [Event.EVENT_ON_WIFI_CONNECTED] (11),
 * [Event.EVENT_ON_WIFI_DISCONNECTED] (12), [Event.EVENT_ON_NETWORK_AVAILABLE] (13) and
 * [Event.EVENT_ON_NETWORK_UNAVAILABLE] (14).
 *
 * Every callback converges on [reconcileWifiState] (the same shape the closed-source original
 * uses: all four `NetworkCallback` methods funnel into one normalizer that compares state,
 * de-bounces and dispatches). This matters most for `onLost`, which used to be missing
 * entirely: with mobile data off there is no replacement default network, so
 * `registerDefaultNetworkCallback` only ever delivers `onLost(wifi)` — and the dispatcher
 * stayed blind, so event 12 was never produced and 「当WIFI连接断开时」 could never fire.
 *
 * Two rules keep this honest:
 *  1. the callbacks' arguments are **never** trusted as the state — every decision re-samples
 *     `ConnectivityManager.activeNetwork` / `getNetworkCapabilities`. `onLost(wifi)` followed
 *     by `onCapabilitiesChanged(cellular)` therefore cannot dispatch 12 twice;
 *  2. "is WiFi connected" is decided by `hasTransport(TRANSPORT_WIFI)` alone, **never** by the
 *     SSID being non-null. Without `ACCESS_FINE_LOCATION`, `WifiInfo.getSSID()` returns the
 *     literal `"<unknown ssid>"` (not null) on API 29+, and an SSID-based predicate would lock
 *     the disconnect path to "another network took over" forever.
 *
 * @author xjunz 2023/10/13
 */
class NetworkEventDispatcher : EventDispatcher() {

    companion object {
        const val EXTRA_WIFI_SSID = 0

        /**
         * De-bounce window for one *unchanged* WiFi state, in [SystemClock.elapsedRealtime]
         * milliseconds. `onCapabilitiesChanged` can be delivered repeatedly while the network
         * keeps re-evaluating, and reading the SSID is a cross-process call into `WifiManager`,
         * so the cached name is only refreshed once per window.
         */
        private const val DEBOUNCE_INTERVAL_MS = 800L
    }

    /** Last reconciled WiFi transport state. Strictly compared — same state never re-dispatches. */
    private var lastWifiConnected = false

    /** WiFi name that went with [lastWifiConnected], used for 「断开连接的WIFI名称」. */
    private var lastWifiSsid: String? = null

    private var lastNetworkAvailable = false

    private var lastWifiStateChangedAt = 0L

    private var lastWifiSsidRefreshAt = 0L

    private val cm by lazy {
        ContextBridge.getContext().getSystemService(ConnectivityManager::class.java)
    }

    private val networkCallback = object : NetworkCallback() {
        override fun onAvailable(network: Network) {
            super.onAvailable(network)
            reconcileWifiState("onAvailable")
        }

        override fun onUnavailable() {
            super.onUnavailable()
            reconcileWifiState("onUnavailable")
        }

        /**
         * The callback that was missing. When WiFi drops and no other default network can take
         * over (mobile data off) this is the *only* delivery, so it must reconcile state itself.
         */
        override fun onLost(network: Network) {
            super.onLost(network)
            reconcileWifiState("onLost")
        }

        @RequiresApi(Build.VERSION_CODES.Q)
        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            reconcileWifiState("onCapabilitiesChanged")
        }
    }

    /** Whether the *current default network* is WiFi. Re-sampled, never inferred from a callback argument. */
    private fun isWifiActive(): Boolean {
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /**
     * Single normalizer for all four callbacks: re-sample → compare with the last reconciled
     * state → dispatch only on a real transition.
     *
     * Dispatch happens *outside* the state lock: the callbacks run on a ConnectivityManager
     * thread, and task callbacks must never be able to hold that thread while this object's
     * monitor is held.
     */
    private fun reconcileWifiState(trigger: String) {
        val events = synchronized(this) { reconcileWifiStateLocked(trigger) }
        for (event in events) {
            dispatchEvents(event)
        }
    }

    @Synchronized
    private fun reconcileWifiStateLocked(trigger: String): List<Event> {
        val events = ArrayList<Event>(2)
        val now = SystemClock.elapsedRealtime()

        // ---- channel 1: 13 / 14, "is there any default network at all" ----
        val networkAvailable = cm.activeNetwork != null
        if (networkAvailable != lastNetworkAvailable) {
            lastNetworkAvailable = networkAvailable
            logcat("NetworkDispatcher: networkAvailable=$networkAvailable trigger=$trigger")
            events += Event.obtain(
                if (networkAvailable) Event.EVENT_ON_NETWORK_AVAILABLE
                else Event.EVENT_ON_NETWORK_UNAVAILABLE
            )
        }

        // ---- channel 2: 11 / 12, keyed on the transport bit alone ----
        val wifiConnected = isWifiActive()
        if (wifiConnected == lastWifiConnected) {
            // De-bounce: the state did not change, so nothing may be dispatched. Reporting the
            // same state again is exactly the duplication `onLost` + `onCapabilitiesChanged`
            // used to produce. The cached name is refreshed at most once per window so a roam
            // keeps 「断开连接的WIFI名称」 accurate without faking a new "connected" event.
            if (wifiConnected && now - lastWifiSsidRefreshAt >= DEBOUNCE_INTERVAL_MS) {
                lastWifiSsidRefreshAt = now
                ConnectivityManagerBridge.getCurrentConnectedWifiSSID()?.let { lastWifiSsid = it }
            }
            return events
        }

        val ssid = if (wifiConnected) {
            ConnectivityManagerBridge.getCurrentConnectedWifiSSID()
        } else {
            null
        }
        val prevSsid = lastWifiSsid
        val flapped = lastWifiStateChangedAt != 0L &&
            now - lastWifiStateChangedAt < DEBOUNCE_INTERVAL_MS
        lastWifiConnected = wifiConnected
        lastWifiSsid = ssid
        lastWifiStateChangedAt = now
        // A real transition always dispatches — suppressing it would reintroduce the bug this
        // class was fixed for. `flapped` only marks the ones that happened within the window so
        // a noisy ROM is visible in the trace instead of being silently swallowed.
        logcat(
            "NetworkDispatcher: wifi=$wifiConnected ssid=$ssid prevSsid=$prevSsid " +
                "trigger=$trigger flapped=$flapped"
        )
        // 11/12 always carry the extra (possibly empty): the variable must never hold
        // "<unknown ssid>", and a *missing* extra would throw downstream in EventFilter.
        if (wifiConnected) {
            events += Event.obtain(Event.EVENT_ON_WIFI_CONNECTED).also {
                it.putExtra(EXTRA_WIFI_SSID, ssid ?: "")
            }
        } else {
            events += Event.obtain(Event.EVENT_ON_WIFI_DISCONNECTED).also {
                it.putExtra(EXTRA_WIFI_SSID, prevSsid ?: "")
            }
        }
        return events
    }

    override fun destroy() {
        cm.unregisterNetworkCallback(networkCallback)
    }

    override fun onRegistered() {
        // Sample the real state *before* registering: the callbacks only ever confirm a
        // transition away from what we already know, they are never the source of truth.
        synchronized(this) {
            lastNetworkAvailable = cm.activeNetwork != null
            lastWifiConnected = isWifiActive()
            lastWifiSsid = if (lastWifiConnected) {
                ConnectivityManagerBridge.getCurrentConnectedWifiSSID()
            } else {
                null
            }
            lastWifiSsidRefreshAt = SystemClock.elapsedRealtime()
            lastWifiStateChangedAt = 0L
        }
        cm.registerDefaultNetworkCallback(networkCallback)
    }
}
