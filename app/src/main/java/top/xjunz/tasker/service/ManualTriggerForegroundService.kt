/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.ensureNotificationChannel
import top.xjunz.tasker.ktx.notificationBuilder
import top.xjunz.tasker.task.applet.criterion.A11yAutoEnabler
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.runtime.ManualTriggerManager
import top.xjunz.tasker.ui.main.MainActivity

/**
 * A foreground service in the app process that owns the manual-trigger
 * bubble. Polls the running AutomatorService (Shizuku or A11y) for the
 * current foreground package; while it matches a manual-trigger rule of an
 * enabled resident task, the bubble is shown. Tapping the bubble asks the
 * AutomatorService to dispatch EVENT_ON_MANUAL_TRIGGER.
 *
 * Lives in the app process (not the privileged Shizuku process) so the
 * bubble can use TYPE_APPLICATION_OVERLAY with the app's own
 * SYSTEM_ALERT_WINDOW permission and be reliably touchable.
 *
 * @author xjunz 2024/11/10
 */
class ManualTriggerForegroundService : Service() {

    companion object {

        private const val CHANNEL_ID = "manual_trigger"

        private const val NOTIFICATION_ID = 2024

        private const val ACTION_STOP = "top.xjunz.tasker.ACTION_STOP_MANUAL_TRIGGER"

        /**
         * Single wait for the A11y service to come up. Android 17 can take well
         * over 5s to bind it; waiting shorter than that made the caller declare
         * failure and force-restart a service that was already starting.
         */
        private const val A11Y_WAIT_TIMEOUT_MS = 8_000L

        /** Kept at 3: total tolerance is ~24s plus the retry gaps. */
        private const val A11Y_WAIT_ATTEMPTS = 3

        var isRunning: Boolean = false

        fun start(context: Context) {
            val intent = Intent(context, ManualTriggerForegroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ManualTriggerForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
            )
        }
    }

    private var workerThread: HandlerThread? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private var manager: ManualTriggerManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Must call startForeground immediately to avoid ForegroundServiceDidNotStartInTimeException
        isRunning = true
        ensureNotificationChannel(CHANNEL_ID, getString(R.string.manual_trigger_service_channel))
        startForeground(NOTIFICATION_ID, buildNotification())

        // Auto-enable accessibility service via Shizuku if not running
        // Run on background thread to avoid ANR
        val worker = HandlerThread("ManualTrigger").also {
            it.start()
            workerThread = it
        }
        val handler = Handler(worker.looper)
        handler.post {
            // A single `get() == null` sample is NOT proof the service is down:
            // the instance WeakReference is briefly cleared while the system
            // (re)binds A11y, which is very slow on some Android 17 builds.
            // Acting on that transient state is what caused the
            // "remove → re-add → remove" loop and the resulting lost events.
            if (A11yAutoEnabler.confirmA11yDown()) {
                logcat("ManualTriggerForegroundService: A11y not running (confirmed down), auto-enabling via Shizuku")
                var enabled = false
                // enableViaShizuku() never restarts a listed service (that would
                // tear down running bubbles/overlays); only if waiting times out
                // repeatedly do we force a restart as a last resort.
                A11yAutoEnabler.enableViaShizuku()
                for (attempt in 1..A11Y_WAIT_ATTEMPTS) {
                    logcat("ManualTriggerForegroundService: A11y wait attempt $attempt/$A11Y_WAIT_ATTEMPTS")
                    if (A11yAutoEnabler.waitForA11y(A11Y_WAIT_TIMEOUT_MS)) {
                        enabled = true
                        logcat("ManualTriggerForegroundService: A11y up on attempt $attempt")
                        break
                    }
                    if (attempt < A11Y_WAIT_ATTEMPTS) {
                        logcat("ManualTriggerForegroundService: A11y enable failed, retrying...")
                        Thread.sleep(1000)
                    }
                }
                if (!enabled) {
                    // Last check before the disruptive path: if it came up at the
                    // very last moment, keep it.
                    if (A11yAutoEnabler.isA11yRunning()) {
                        enabled = true
                        logcat("ManualTriggerForegroundService: A11y running after final check, skip force-restart")
                    } else {
                        logcat("ManualTriggerForegroundService: A11y still down, force-restarting once")
                        A11yAutoEnabler.restartViaShizuku()
                        if (A11yAutoEnabler.wasLastRestartSkippedForCooldown()) {
                            // A recent restart already tore the service down; the
                            // system just needs more time to bind it. Give it one
                            // more full wait instead of declaring failure.
                            logcat("ManualTriggerForegroundService: restart skipped (cooldown), giving A11y another ${A11Y_WAIT_TIMEOUT_MS}ms")
                        }
                        enabled = A11yAutoEnabler.waitForA11y(A11Y_WAIT_TIMEOUT_MS)
                        logcat("ManualTriggerForegroundService: post-restart A11y enabled=$enabled")
                    }
                }
                if (!enabled) {
                    logcat("ManualTriggerForegroundService: A11y auto-enable failed, continuing anyway")
                    // Don't stop the service — let the manager run; tick() will detect
                    // service availability and show bubbles once the service is up.
                }
            } else {
                logcat("ManualTriggerForegroundService: A11y running (transient down ignored), skip auto-enable")
            }
            manager = ManualTriggerManager(
                looper = worker.looper,
                getTasks = { LocalTaskManager.getEnabledResidentTasks() },
                getCurrentPackage = {
                    runCatching {
                        serviceController.requireService().getCurrentPackage()
                    }.getOrNull()
                },
                dispatch = { pkg, taskId ->
                    logcat("ManualTriggerForegroundService: dispatching onManualTriggerTapped pkg=$pkg taskId=$taskId")
                    runCatching {
                        serviceController.requireService().onManualTriggerTapped(pkg, taskId)
                    }.onFailure {
                        logcat("ManualTriggerForegroundService: dispatch failed - ${it.message}")
                    }
                }
            )
            manager?.start()
            logcat("ManualTriggerForegroundService: started")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(true)
            manager?.destroy()
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    /**
     * Rotation / resize lands here while the service is alive.
     *
     * The bubble is anchored by a stored ratio, but the window still holds pixel x/y that were
     * resolved for the old screen; without this callback a rotation would leave every bubble
     * clamped against the new edge (the "all bubbles in one corner" symptom). Runtime callbacks
     * are not guaranteed on every device, so the overlay also re-resolves on show/reposition.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        manager?.repositionAll()
    }

    override fun onDestroy() {
        isRunning = false
        manager?.destroy()
        workerThread?.quitSafely()
        workerThread = null
        logcat("ManualTriggerForegroundService: destroyed")
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return notificationBuilder(CHANNEL_ID)
            .setContentTitle(getString(R.string.manual_trigger_service_title))
            .setContentText(getString(R.string.manual_trigger_service_desc))
            .setSmallIcon(R.drawable.baseline_info_24)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        // Kept for source compatibility with older callers; channels are
        // created through ensureNotificationChannel() which no-ops below API 26.
        ensureNotificationChannel(CHANNEL_ID, getString(R.string.manual_trigger_service_channel))
    }
}
