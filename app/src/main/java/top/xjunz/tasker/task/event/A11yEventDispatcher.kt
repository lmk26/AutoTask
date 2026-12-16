/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import android.app.Notification
import android.os.Looper
import android.os.SystemClock
import android.util.ArraySet
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.os.HandlerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.bridge.PackageManagerBridge
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.EventDispatcher
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.premium.PremiumMixin
import top.xjunz.tasker.service.A11yAutomatorService
import top.xjunz.tasker.service.ShizukuAutomatorService
import top.xjunz.tasker.service.isPremium
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.runtime.PreviousAppRecorder
import top.xjunz.tasker.uiautomator.CoroutineUiAutomatorBridge
import java.lang.ref.WeakReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * @author xjunz 2022/10/29
 */
class A11yEventDispatcher(looper: Looper, private val bridge: CoroutineUiAutomatorBridge) :
    EventDispatcher(), CoroutineScope, PremiumMixin.Callback {

    override val coroutineContext: CoroutineContext = HandlerCompat.createAsync(looper)
        .asCoroutineDispatcher("A11yEventCoroutineDispatcher") + SupervisorJob()

    private val activityRecords = ArraySet<Int>()

    private var latestPackageName: String? = null
    private var latestActivityName: String? = null
    private var latestPaneTitle: String? = null
    private var latestPackageEnterTime: Long = 0L
    private var latestActivityEnterTime: Long = 0L

    /**
     * Platform timestamp ([AccessibilityEvent.getEventTime]) of the accessibility event
     * currently being processed, stamped onto every [Event] this pass dispatches.
     *
     * A field rather than a parameter because there is exactly one dispatch entry point and
     * this dispatcher runs on a single accessibility looper thread — threading it through
     * every `newEvent()` call site would be noise, and forgetting it at one site would
     * silently make that event look ageless.
     */
    private var currentEventTime: Long = 0L

    private var pendingStopJob: WeakReference<Job>? = null

    /**
     * Milliseconds the current app has been in the foreground (0 when unknown).
     */
    fun getDurationInCurrentAppMills(): Long {
        val now = System.currentTimeMillis()
        return if (latestPackageEnterTime > 0) now - latestPackageEnterTime else 0L
    }

    /**
     * Milliseconds the current activity has been shown (0 when unknown).
     */
    fun getDurationInCurrentActMills(): Long {
        val now = System.currentTimeMillis()
        return if (latestActivityEnterTime > 0) now - latestActivityEnterTime else 0L
    }

    fun activate(isInInspectorMode: Boolean) {
        bridge.addOnAccessibilityEventListener {
            processAccessibilityEvent(it)
        }
        bridge.startReceivingEvents()
        if (!isPremium && !isInInspectorMode) {
            val job = launch {
                delay(6.toDuration(DurationUnit.HOURS))
                if (isAppProcess) {
                    A11yAutomatorService.get()?.destroy()
                } else {
                    ShizukuAutomatorService.get()?.destroy()
                }
            }
            pendingStopJob = WeakReference(job)
            PremiumMixin.addOnPremiumStateChangedCallback(this)
        }
    }

    override fun destroy() {
        cancel()
        bridge.stopReceivingEvents()
    }

    override fun onRegistered() {
        /* no-op */
    }

    private fun processAccessibilityEvent(event: AccessibilityEvent) {
        val packageName = event.packageName?.toString() ?: return
        // Do not send events from the host application!
        if (packageName == BuildConfig.APPLICATION_ID) return
        val className = event.className?.toString()
        dispatchEventsFromAccessibilityEvent(event, packageName, className)
    }

    private fun dispatchEventsFromAccessibilityEvent(
        a11yEvent: AccessibilityEvent,
        packageName: String,
        className: String?
    ) {
        val firstText = a11yEvent.text.firstOrNull()?.toString()
        val prevPaneTitle = latestPaneTitle
        // The platform's own timestamp for this event, not our receipt time: a backlog
        // usually sits *upstream* of this listener, so "now" would look fresh for events that
        // are hundreds of milliseconds old. Same uptimeMillis() base as
        // SystemClock.uptimeMillis(), so consumers can compute an age from it.
        // Held in a field for the duration of this pass (this dispatcher runs on a single
        // accessibility looper thread) so every event dispatched below carries it without
        // each call site having to thread it through.
        currentEventTime = a11yEvent.eventTime
        if (!firstText.isNullOrEmpty()
            && a11yEvent.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            && a11yEvent.contentChangeTypes != AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED
        ) {
            latestPaneTitle = firstText
        }

        when (a11yEvent.eventType) {
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                if (className == Toast::class.java.name) {
                    dispatchEvents(newEvent(Event.EVENT_ON_TOAST_RECEIVED, packageName))
                } else if (className == Notification::class.java.name) {
                    NotificationCache.onNotificationReceived(
                        packageName, firstText ?: ""
                    )
                    dispatchEvents(newEvent(Event.EVENT_ON_NOTIFICATION_RECEIVED, packageName))
                }
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val isNewActivity = className != null
                        && className != latestActivityName
                        && isActivity(packageName, className)

                if (isNewActivity) {
                    if (latestPackageName != packageName) {
                        dispatchPackageChange(packageName, className, prevPaneTitle)
                    } else {
                        latestActivityName = className
                        latestActivityEnterTime = System.currentTimeMillis()
                        logcat("A11yEventDispatcher: act enter $className time=$latestActivityEnterTime")
                        dispatchEvents(newEvent(Event.EVENT_ON_NEW_WINDOW, packageName))
                    }
                } else {
                    dispatchEvents(newEvent(Event.EVENT_ON_NEW_WINDOW, packageName))
                }
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // Do NOT derive "package entered" from content-changed events.
                //
                // This was tried (commit 01b3656) to work around ROMs that never emit
                // TYPE_WINDOW_STATE_CHANGED for full-screen SurfaceView apps such as the
                // camera on OnePlus PLK110 / Android 17. Two problems made it a net loss:
                //
                //  1. It did not fix the camera at all — `pkg enter(via contentChanged)
                //     com.oplus.camera` never showed up in the bugreports, because the
                //     content-changed events we do receive carry the *previous* package.
                //  2. It made every content-changed event a task trigger. Content-changed
                //     fires dozens of times per second on those screens, so resident tasks
                //     were woken continuously (72 launches in 54s, one every ~0.75s) and
                //     could never settle. Users reported this as "it keeps repeating".
                //
                // The reliable fix for those ROMs is on the judgement side: PkgEnteredFilter
                // reads the live foreground package instead of waiting for an event (87750f7).
                dispatchEvents(newEvent(Event.EVENT_ON_CONTENT_CHANGED, packageName))
            }

            else -> {
                // dispatchEvents(newEvent(Event.EVENT_ON_CONTENT_CHANGED, packageName))
            }
        }
    }

    /**
     * Handles a transition to a **new** foreground package: dispatches the enter / exit /
     * new-window triple and refreshes the cached package/activity state.
     *
     * Shared by [AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED] and
     * [AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED] so the two sources cannot drift apart.
     * The state update happens *before* the dispatch on purpose: listeners run synchronously
     * and may call back into [getCurrentComponentInfo]/[getDurationInCurrentAppMills], which
     * must already describe the new package.
     *
     * [actName] is `null` for many content-changed events. That is not a reason to skip the
     * change — [latestPackageName] still has to move forward, otherwise every later event
     * would keep comparing against a stale package. When [actName] is known it is validated
     * with [isActivity]; when it is unknown the cached activity name is simply dropped rather
     * than being carried over from the previous package (that would be a lie).
     *
     * @param viaContentChanged `true` when the change was inferred from a content-changed
     *        event rather than a window-state change (diagnostics only).
     */
    private fun dispatchPackageChange(
        packageName: String,
        actName: String?,
        prevPaneTitle: String?,
        viaContentChanged: Boolean = false
    ) {
        // Validated here (not by the caller) so both branches share one rule. A `null`
        // activity name is accepted as-is (content-changed events frequently carry none); an
        // unknown/invisible class simply leaves the activity name empty instead of blocking
        // the package change.
        val resolvedActName = actName?.takeIf { isActivity(packageName, it) }
        val newWindowEvent = newEvent(Event.EVENT_ON_NEW_WINDOW, packageName, resolvedActName)
        val enterEvent =
            newEvent(Event.EVENT_ON_PACKAGE_ENTERED, packageName, resolvedActName)
        val prevPackageName = latestPackageName
        val prevActivityName = latestActivityName
        val now = System.currentTimeMillis()
        latestPackageName = packageName
        latestActivityName = resolvedActName
        latestPackageEnterTime = now
        latestActivityEnterTime = now
        // This is the only place that has proven the *package* changed (a same-package activity
        // change takes the other branch in the caller), so it is the one correct feed for
        // 「返回之前的应用程序」's per-launch memory. No-op unless some task currently running a
        // launch that contains that action has armed a recorder.
        PreviousAppRecorder.onForegroundPackageChanged(packageName)
        if (prevPackageName != null) {
            val exitEvent = Event.obtain(
                Event.EVENT_ON_PACKAGE_EXITED, prevPackageName, prevActivityName, prevPaneTitle,
                currentEventTime
            )
            dispatchEvents(enterEvent, exitEvent, newWindowEvent)
        } else {
            dispatchEvents(enterEvent, newWindowEvent)
        }
        if (viaContentChanged) {
            // Lets logcat tell "dispatched from WINDOW_STATE" apart from
            // "recovered from WINDOW_CONTENT_CHANGED" — the whole point of this change.
            logcat(
                "A11yEventDispatcher: pkg enter(via contentChanged) $packageName act=$actName"
            )
        } else {
            logcat("A11yEventDispatcher: pkg enter $packageName time=$latestPackageEnterTime")
        }
    }

    private fun newEvent(
        event: Int,
        packageName: String,
        actName: String? = latestActivityName,
        paneTitle: String? = latestPaneTitle,
        timestamp: Long = currentEventTime
    ): Event {
        return Event.obtain(event, packageName, actName, paneTitle, timestamp)
    }

    fun getCurrentComponentInfo(): ComponentInfoWrapper {
        return ComponentInfoWrapper(latestPackageName!!, latestActivityName, latestPaneTitle)
    }

    private fun isActivity(pkgName: String, actName: String): Boolean {
        val hashCode = 31 * pkgName.hashCode() + actName.hashCode()
        if (activityRecords.contains(hashCode)) return true
        if (activityRecords.contains(-hashCode)) return false
        return if (PackageManagerBridge.isActivityExistent(pkgName, actName)) {
            activityRecords.add(hashCode)
            true
        } else {
            activityRecords.add(-hashCode)
            false
        }
    }

    override fun onPremiumStateChanged(isPremium: Boolean) {
        if (isPremium) {
            pendingStopJob?.get()?.cancel()
        }
    }
}