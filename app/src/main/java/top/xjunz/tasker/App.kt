/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker

import android.app.Application
import android.content.SharedPreferences
import android.content.res.Resources.Theme
import android.os.Build
import androidx.lifecycle.MutableLiveData
import com.microsoft.appcenter.AppCenter
import com.microsoft.appcenter.analytics.Analytics
import com.microsoft.appcenter.crashes.Crashes
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.sui.Sui
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.tasker.api.UpdateInfo
import top.xjunz.tasker.bridge.ClipboardManagerBridge
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboard
import top.xjunz.tasker.engine.runtime.PageIdentityProvider
import top.xjunz.tasker.service.serviceController
import top.xjunz.tasker.premium.PremiumMixin
import java.io.File


/**
 * @author xjunz 2021/6/25
 */
val isAppProcess: Boolean get() = App.instance != null

val isPrivilegedProcess: Boolean get() = !isAppProcess

val app: App get() = requireNotNull(App.instance)

const val upForGrabs = true

class App : Application() {

    var updateInfo = MutableLiveData<UpdateInfo>()

    private var appThemeRef: Theme? = null

    /**
     * Theme used to resolve theme attributes outside of an Activity window, e.g.
     * [top.xjunz.tasker.ui.main.ColorScheme] and spannable colors.
     *
     * This used to be a [WeakReference]. That made color resolution unreliable
     * across configuration changes: once the Activity that owned the theme was
     * destroyed and GC collected it before the recreated Activity called
     * [setAppTheme], every theme lookup crashed with "Required value was null".
     * A [Theme] only references the Application resources, never the Activity,
     * so holding it strongly does not leak the Activity. The device default
     * theme is used as a last resort so that attribute resolution never throws.
     */
    val appTheme: Theme
        get() = appThemeRef ?: resources.newTheme().apply {
            applyStyle(android.R.style.Theme_DeviceDefault, true)
        }

    companion object {

        var instance: App? = null
            private set

        private const val SHARED_FILE_CACHE_SUBDIR_NAME = "share"
    }

    fun setAppTheme(theme: Theme) {
        appThemeRef = theme
    }

    fun getSharedFileCacheDir(): File {
        return File(cacheDir, SHARED_FILE_CACHE_SUBDIR_NAME)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        // The engine's "once per page" applet needs to know which page the user is on, but the
        // engine module cannot depend on the service layer. Install the provider here; it is
        // queried lazily at run time, so the service being down simply yields `null`.
        PageIdentityProvider.currentPage = {
            runCatching {
                val info = serviceController.requireService().getCurrentComponentInfo()
                val pkg = info.packageName
                if (pkg.isNullOrEmpty()) null else pkg + "/" + (info.activityName ?: "")
            }.getOrNull()
        }
        Sui.init(BuildConfig.APPLICATION_ID)
        if (!BuildConfig.DEBUG) {
            AppCenter.start(
                this, "5cc80607-5168-4c05-b3d6-acbbfc25f8df",
                Analytics::class.java, Crashes::class.java
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Exempt all non-SDK interfaces so the reflection this app relies on
            // keeps working. Non-SDK restrictions apply to every app regardless
            // of targetSdkVersion (since Android 9), and Android 16 ships an
            // updated restriction list, which is why hiddenapibypass is pinned
            // to 6.1+ -- version 4.3 predates Android 16.
            HiddenApiBypass.addHiddenApiExemptions("")
        }
        PremiumMixin.premiumContextStoragePath =
            File(getExternalFilesDir(""), PremiumMixin.PREMIUM_CONTEXT_FILE_NAME).path
        PremiumMixin.loadPremiumFromFileSafely()
        // File logging works in all builds; the "debug log to local" switch
        // gates writes. Debug-only init made release builds silently drop
        // diagnostics exactly when they were needed.
        getExternalFilesDir("")?.let { TraceFileLog.init(it) }
        // Retention is a user choice (3h/6h); apply it before the switch so the
        // first line written already obeys the window.
        TraceFileLog.retentionHours = TraceFileLog.normalizedRetention(
            Preferences.debugLogRetentionHours
        )
        if (!isPrivilegedProcess) {
            TraceFileLog.enabled = Preferences.enableDebugLog
        }
        // The rule clipboard keeps "copied rules" alive across task editors. Its clipboard mode
        // writes through the same bridge the task applets use, so there is a single place that
        // touches ClipboardManager. Installed only in the app process: the privileged process has
        // no UI and must never hold a payload.
        if (!isPrivilegedProcess) {
            RuleClipboard.bridge = ClipboardManagerBridge
        }
    }

    fun sharedPrefsOf(name: String): SharedPreferences {
        return getSharedPreferences(name, MODE_PRIVATE)
    }
}

