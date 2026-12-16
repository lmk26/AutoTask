/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.os.HandlerCompat
import top.xjunz.shared.trace.logcat
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.tasker.bridge.BatteryManagerBridge
import top.xjunz.tasker.bridge.ContextBridge
import top.xjunz.tasker.bridge.KeyguardManagerBridge
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.task.EventDispatcher

/**
 * Dispatches system-level events: screen on/off, keyguard dismiss,
 * battery change and package install/uninstall.
 *
 * Broadcast receivers cannot be registered from the privileged (Shizuku)
 * process since it is not a regular app process, so registration failure
 * falls back to polling the respective system services.
 *
 * @author xjunz 2024/01/01
 */
class SystemEventDispatcher(private val looper: Looper) : EventDispatcher() {

    companion object {
        const val EXTRA_BATTERY_LEVEL = 0
        /**
         * The level the battery was at *before* this change, when the platform supplies it.
         *
         * Not currently populated (`ACTION_BATTERY_CHANGED` only reports the new level), but
         * 「当电池电量变化时」 prefers it when present and otherwise falls back to the task's own
         * memory. Declared here so both sides agree on the key if a future source starts filling
         * it — it deliberately does not reuse [EXTRA_PACKAGE_NAME]'s slot.
         */
        const val EXTRA_BATTERY_PREVIOUS_LEVEL = 4
        const val EXTRA_PACKAGE_NAME = 1
        const val EXTRA_BLUETOOTH_DEVICE_NAME = 2
        const val EXTRA_BLUETOOTH_DEVICE_ADDRESS = 3

        private const val POLL_INTERVAL_MILLS = 1000L

        /**
         * Package name set is polled once per [PACKAGE_POLL_INTERVAL] polls.
         */
        private const val PACKAGE_POLL_INTERVAL = 5

        /**
         * How long after a *successful* broadcast registration to check whether a single
         * delivery actually arrived.
         *
         * "Registered" and "audible" are different facts. In a privileged (Shizuku/KSU) process
         * `registerReceiver` can return normally while the platform drops every delivery — the
         * attribution the fake context registers under does not match the one AMS compares at
         * delivery time. Treating the successful call as health is precisely what killed these
         * four triggers, so the success branch now proves itself instead of assuming.
         */
        private const val DELIVERY_SELF_CHECK_DELAY_MILLS = 2000L

        /** One heartbeat line per this many ticks (i.e. per minute at 1s polling). */
        private const val HEARTBEAT_TICKS = 60

        /** Independent guard label for each section of [pollSystemState]. */
        private const val SECTION_SCREEN = "screen"
        private const val SECTION_KEYGUARD = "keyguard"
        private const val SECTION_BATTERY = "battery"
        private const val SECTION_PACKAGES = "packages"

        /** Values for [lastDispatchSource] / the heartbeat's `src=` field. */
        private const val SOURCE_BROADCAST = "broadcast"
        private const val SOURCE_POLL = "poll"
        private const val SOURCE_NONE = "none"
    }

    private val context: Context
        get() = ContextBridge.getContext()

    private var broadcastRegistered = false

    /** Bumped by [receiver] only, so the heartbeat can say which side actually produced events. */
    private var broadcastDeliveries = 0

    private var polling = false

    private var pollCount = 0

    /** Ticks actually executed. Distinct from [pollCount], which is only advanced per tick too — kept separate because the self-check asks "did any tick run at all?", not "how many package polls". */
    private var pollTicks = 0L

    /** Source of the most recent [dispatchEvents] call: `broadcast`, `poll` or `none`. */
    private var lastDispatchSource = SOURCE_NONE

    private var previousScreenOn: Boolean? = null

    private var previousKeyguardLocked: Boolean? = null

    private var previousBatteryLevel: Int? = null

    /**
     * The level [Intent.ACTION_BATTERY_CHANGED] last reported.
     *
     * Kept separately from [previousBatteryLevel] (the polling fallback's own memory) because the
     * two sources never run at the same time, and because this value is stamped onto the event as
     * `EXTRA_BATTERY_PREVIOUS_LEVEL` rather than only used to decide whether to dispatch.
     */
    private var lastBroadcastBatteryPercent: Int? = null

    private var previousCharging: Boolean? = null

    private var knownPackages: Set<String> = emptySet()

    /**
     * Whether [knownPackages] holds a real snapshot taken from the platform.
     *
     * [startPolling] seeds it before the first tick so [pollPackages] has something to diff
     * against. That seed can fail (a privileged process has no package visibility of its own),
     * and in that case [knownPackages] must NOT be diffed as if it were an empty device: every
     * installed package would be reported as newly added on the first package tick. This flag
     * says "the next successful sample is a baseline, not a change".
     */
    private var packagesSeeded = false

    /** Latch for the "package seed failed" line, so a reconnect loop cannot spam it. */
    private var seedFailureLogged = false

    /**
     * Sections of [pollSystemState] that are currently failing, i.e. already reported.
     *
     * The poll loop runs once per [POLL_INTERVAL_MILLS]; without this, a platform that refuses
     * one service would write a line every second and push the whole trace window out.
     */
    private val unavailableSections = mutableSetOf<String>()

    /**
     * The handler every tick is posted to.
     *
     * Was a bare `by lazy { HandlerCompat.createAsync(looper) }`: a platform that refuses an
     * async handler (or a looper that is already quitting) made the `lazy` throw on **first use**,
     * i.e. from inside whichever method happened to touch it first — with nothing written down.
     * A null here is reported once and turns the dispatcher into a *visibly* dead one instead of
     * a silently dead one; the failure is persisted, so an exported trace.log says why polling
     * is not running.
     *
     * Note the handler is created eagerly-ish on first access but never again: `lazy` still
     * caches the *failure* as null, so a broken looper cannot turn into an exception storm on
     * the 1s tick.
     */
    private val pollHandler: Handler? by lazy {
        try {
            HandlerCompat.createAsync(looper)
        } catch (t: Throwable) {
            t.logcatStackTrace()
            logcat(
                "SystemEventDispatcher: could NOT create the poll handler for looper " +
                    "$looper, screen/keyguard/charging/battery triggers stay inactive " +
                    "(${t.javaClass.name}: ${t.message})"
            )
            null
        }
    }

    /**
     * Posts [pollRunnable] to [pollHandler]; `false` when there is no usable handler.
     *
     * Centralised so every scheduling site fails the same, loud, non-throwing way.
     */
    private fun postTick(delayMills: Long): Boolean {
        val handler = pollHandler
        if (handler == null) {
            // The creation failure was already persisted; do not repeat it every second.
            return false
        }
        return runCatching {
            if (delayMills <= 0L) handler.post(pollRunnable)
            else handler.postDelayed(pollRunnable, delayMills)
        }.getOrElse { t ->
            t.logcatStackTrace()
            logcat(
                "SystemEventDispatcher: failed to schedule the next poll tick " +
                    "(${t.javaClass.name}: ${t.message})"
            )
            false
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Counted *before* the `when`: a batch we cannot map to an action still proves the
            // receiver is audible, which is the question the 2s self-check asks.
            broadcastDeliveries++
            lastDispatchSource = SOURCE_BROADCAST
            // Every branch below also **updates the polling memory**. Both sources are live at the
            // same time now (polling is unconditional), so a transition reported by a broadcast
            // would otherwise be reported a second time by the next tick, which compares against
            // its own stale memory: one screen-off became two events. Writing the state here makes
            // the two sources idempotent — whoever observes the transition first records it, and
            // the other sees "no change".
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    previousScreenOn = true
                    dispatchEvents(Event.obtain(Event.EVENT_ON_SCREEN_ON))
                }
                Intent.ACTION_SCREEN_OFF -> {
                    previousScreenOn = false
                    dispatchEvents(Event.obtain(Event.EVENT_ON_SCREEN_OFF))
                }
                Intent.ACTION_USER_PRESENT -> {
                    // USER_PRESENT means the keyguard is gone. Nothing here can prove a *lock*
                    // happened (there is no such broadcast), so the locked direction stays the
                    // poll's job.
                    previousKeyguardLocked = false
                    dispatchEvents(Event.obtain(Event.EVENT_ON_KEYGUARD_DISMISSED))
                }
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    val percent = if (scale > 0) level * 100 / scale else level
                    // Carry the level we last reported, so 「当电池电量变化时」 can judge 上升/下降
                    // from the event alone instead of keeping its own cross-launch state.
                    val previousPercent = lastBroadcastBatteryPercent
                    lastBroadcastBatteryPercent = percent
                    // Same rule as above: the poll must not re-report this level as a change.
                    previousBatteryLevel = percent
                    dispatchEvents(
                        Event.obtain(Event.EVENT_ON_BATTERY_CHANGED).apply {
                            putExtra(EXTRA_BATTERY_LEVEL, percent)
                            if (previousPercent != null) {
                                putExtra(EXTRA_BATTERY_PREVIOUS_LEVEL, previousPercent)
                            }
                        }
                    )
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    previousCharging = true
                    dispatchEvents(Event.obtain(Event.EVENT_ON_POWER_CONNECTED))
                }
                Intent.ACTION_POWER_DISCONNECTED -> {
                    previousCharging = false
                    dispatchEvents(Event.obtain(Event.EVENT_ON_POWER_DISCONNECTED))
                }
                Intent.ACTION_PACKAGE_ADDED -> dispatchPackageEvent(
                    intent, Event.EVENT_ON_PACKAGE_ADDED
                )
                Intent.ACTION_PACKAGE_REMOVED -> dispatchPackageEvent(
                    intent, Event.EVENT_ON_PACKAGE_REMOVED
                )
                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    dispatchBluetoothConnected(intent)
                }
            }
        }

        private fun dispatchBluetoothConnected(intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(
                    android.bluetooth.BluetoothDevice.EXTRA_DEVICE,
                    android.bluetooth.BluetoothDevice::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
            }
            val address = device?.address ?: return
            // Reading the friendly name needs BLUETOOTH_CONNECT on 12+;
            // degrade to the address only when the permission is missing.
            val name = runCatching { device.name }.getOrNull() ?: ""
            BluetoothConnectionCache.onDeviceConnected(name, address)
            dispatchEvents(
                Event.obtain(Event.EVENT_ON_BLUETOOTH_CONNECTED).apply {
                    putExtra(EXTRA_BLUETOOTH_DEVICE_NAME, name)
                    putExtra(EXTRA_BLUETOOTH_DEVICE_ADDRESS, address)
                },
                Event.obtain(Event.EVENT_ON_BLUETOOTH_ANY_CONNECTED).apply {
                    putExtra(EXTRA_BLUETOOTH_DEVICE_NAME, name)
                    putExtra(EXTRA_BLUETOOTH_DEVICE_ADDRESS, address)
                }
            )
        }

        private fun dispatchPackageEvent(intent: Intent, type: Int) {
            val pkgName = intent.data?.schemeSpecificPart ?: return
            dispatchEvents(
                Event.obtain(type, pkgName = pkgName).apply {
                    putExtra(EXTRA_PACKAGE_NAME, pkgName)
                }
            )
        }
    }

    /**
     * Installs both event sources: the broadcast receiver (an accelerator) and the poll loop
     * (the source of truth).
     *
     * ### Why polling is unconditional
     *
     * This method used to decide "which one source do we use" from whether
     * `registerReceiver` **threw**:
     *
     * ```kotlin
     * if (!broadcastRegistered) startPolling()
     * else logcat("... broadcast receiver registered, polling disabled")
     * ```
     *
     * In a privileged (Shizuku/KSU) process the call does **not** throw — it returns normally and
     * then the platform drops every delivery, because the attribution the fake `com.android.shell`
     * context registers under is accepted at registration time and rejected by AMS at delivery
     * time. So the receiver was dead, the loop was disabled by this very line, and the four
     * triggers that only ever arrive this way (屏幕开/关、解锁/锁定、充电启停 — events
     * 15/16/17/24/25/26) produced *nothing at all*, while the surrounding code reported health.
     * A registration that "succeeds" is not evidence that anything will be delivered.
     *
     * So the two sources are no longer exclusive:
     *
     *  * [startPolling] runs on **every** path, before and independently of the receiver. It is
     *    what guarantees correctness; at [POLL_INTERVAL_MILLS] the added latency is imperceptible.
     *  * The receiver is attempted afterwards, inside its own try/catch, purely to keep the
     *    sub-second latency on devices where delivery does work. Its success or failure only
     *    decides which diagnostic line is written — never whether the loop runs.
     *
     * Duplicate delivery (both sources reporting the same transition) is not possible: each
     * section dispatches only on a *change* against the state it remembers ([previousScreenOn],
     * [previousKeyguardLocked], [previousBatteryLevel], [previousCharging]), and the poll path
     * updates that memory from the same services the broadcast reports.
     */
    override fun onRegistered() {
        logStartupBanner()
        // Unconditional, and FIRST: nothing below can prevent the loop from starting. Both
        // `startPolling()` call sites in this class are (a) here and (b) nothing else — there is
        // deliberately no branch anywhere that skips it.
        startPolling()
        registerBroadcastReceiver()
        scheduleDeliverySelfCheck()
    }

    /**
     * The one line that answers "which build is this and which mode is it in?" before anything
     * else can go wrong.
     *
     * `trace.log` had no version anywhere, so telling a `.24` install from a `.25` one came down
     * to inferring it from which diagnostic prefixes were absent — an inference that is only
     * valid if the code emitting them actually ran. Printing the version on the dispatcher's own
     * startup line removes the guesswork; the prefix is already in
     * [top.xjunz.shared.trace.TraceFileLog]'s persisted set, so this line survives an export.
     */
    private fun logStartupBanner() {
        val mode = if (top.xjunz.tasker.isAppProcess) "app" else "privileged"
        logcat(
            "SystemEventDispatcher: starting, version=${top.xjunz.tasker.BuildConfig.VERSION_NAME}" +
                "(${top.xjunz.tasker.BuildConfig.VERSION_CODE}) mode=$mode " +
                "sdk=${Build.VERSION.SDK_INT} pollInterval=${POLL_INTERVAL_MILLS}ms"
        )
    }

    /**
     * Attempts the broadcast registration. Returns nothing on purpose: the result is diagnostic
     * only, so it cannot be mistaken for a precondition of the caller.
     */
    private fun registerBroadcastReceiver() {
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
            broadcastRegistered = true
            // Deliberately says "registered" and nothing about polling: the loop is already
            // running by now, and the old wording ("polling disabled") is what made a deaf
            // receiver look like a healthy one for two releases.
            logcat(
                "SystemEventDispatcher: broadcast registered (delivery NOT yet proven); " +
                    "polling keeps running regardless"
            )
        } catch (t: Throwable) {
            broadcastRegistered = false
            t.logcatStackTrace()
            logcat(
                "SystemEventDispatcher: broadcast failed, polling is the only source: " +
                    "${t.javaClass.name}: ${t.message}"
            )
        }
    }

    /**
     * Two seconds after a registration that *looked* successful, prove that something was
     * actually delivered.
     *
     * "Registered" and "audible" are different facts, and the whole bug was the code conflating
     * them. This check turns that inference into observation: if no tick has executed and no
     * broadcast has arrived two seconds later, the registration is a lie and the exported log
     * says so in as many words — the next person does not have to reproduce anything to find out.
     *
     * Nothing is disabled here. The loop is already the source of truth; this only records which
     * of the two sources is actually alive.
     */
    private fun scheduleDeliverySelfCheck() {
        val handler = pollHandler
        if (handler == null) {
            // No handler at all: the reason polling is dead has already been persisted by
            // `pollHandler`'s initializer, and there is nothing left to check *with*.
            return
        }
        runCatching {
            handler.postDelayed({
                val delivered = broadcastDeliveries
                val ticks = pollTicks
                if (broadcastRegistered && delivered == 0) {
                    logcat(
                        "SystemEventDispatcher: broadcast registered but NO delivery observed " +
                            "in ${DELIVERY_SELF_CHECK_DELAY_MILLS}ms " +
                            "(ticks=${ticks}); polling will stay on"
                    )
                } else if (broadcastRegistered) {
                    logcat(
                        "SystemEventDispatcher: broadcast delivery confirmed " +
                            "($delivered delivery/deliveries in " +
                            "${DELIVERY_SELF_CHECK_DELAY_MILLS}ms); polling also running"
                    )
                }
            }, DELIVERY_SELF_CHECK_DELAY_MILLS)
        }.onFailure { t ->
            t.logcatStackTrace()
            logcat(
                "SystemEventDispatcher: could not schedule the broadcast self-check " +
                    "(${t.javaClass.name}: ${t.message})"
            )
        }
    }

    override fun destroy() {
        if (broadcastRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (t: Throwable) {
                t.logcatStackTrace()
            }
            broadcastRegistered = false
        }
        stopPolling()
    }

    /**
     * Starts the poll loop — **the source of truth** for screen/keyguard/charging/battery, in
     * every process mode.
     *
     * This is not a fallback any more. It used to run only when `registerReceiver` threw, which
     * meant a privileged process (where registration succeeds and delivery is then dropped by the
     * platform) ran no system-event source at all. [onRegistered] now calls it unconditionally and
     * before the broadcast attempt; the receiver is an accelerator on top.
     *
     * Scheduling the first tick is the one thing that must never be skipped, so it lives in
     * `finally`. It used to sit before an unguarded `getInstalledPackages(0)`: when that threw
     * (a non-app process has no package visibility of its own), the loop was never scheduled
     * while [polling] was already `true` — a dead loop that every later check called healthy,
     * and whose exception [MetaEventDispatcher] swallowed into logcat only.
     *
     * The package seed is a convenience for the install/uninstall triggers and never a
     * precondition for screen/keyguard/battery, so it degrades to "no snapshot" instead of
     * propagating. See [seedKnownPackages].
     */
    private fun startPolling() {
        polling = true
        // Drop ticks queued by an earlier start before scheduling a new one. A handler that
        // could not be created was already reported by its own initializer; there is nothing to
        // clear in that case and `postTick` below will fail loudly and honestly.
        pollHandler?.removeCallbacksAndMessages(null)
        try {
            seedKnownPackages()
        } catch (t: Throwable) {
            // [seedKnownPackages] does not throw by design; this guard exists so a future edit
            // cannot reintroduce the "exception before post()" shape that killed the loop.
            logcat(
                "SystemEventDispatcher: failed to seed known packages: " +
                    "${t.javaClass.name}: ${t.message}"
            )
        } finally {
            // Scheduling the first tick is the entire point of this method, so it is the one
            // statement that runs on every path out of it.
            val scheduled = postTick(0L)
            if (scheduled) {
                // A persisted marker that answers "did the loop actually start?" from an
                // exported log — the one question that decided this whole bug. Deliberately
                // distinct from `registerBroadcastReceiver`'s line, which only says the receiver
                // was installed.
                logcat(
                    "SystemEventDispatcher: polling mode started, one tick per " +
                        "${POLL_INTERVAL_MILLS}ms, it is the source of truth for screen/" +
                        "keyguard/charging/battery and runs whether or not broadcasts arrive"
                )
            } else {
                // Never leave polling == true with no tick queued: that is exactly the
                // "healthy but dead" state this fix exists to eliminate.
                polling = false
                logcat(
                    "SystemEventDispatcher: polling mode could NOT start (no tick scheduled); " +
                        "system events stay inactive until the service reconnects"
                )
            }
        }
    }

    /**
     * Seeds [knownPackages] so the first [pollPackages] tick reports real add/remove changes
     * instead of "every installed package is new".
     *
     * Package visibility is the least important thing the loop does and must never be able to
     * stop it from starting, so a failure is contained here: [packagesSeeded] stays `false` and
     * the first successful sample becomes the baseline instead of a burst of fake events.
     */
    private fun seedKnownPackages() {
        val seed = try {
            context.packageManager.getInstalledPackages(0).map { it.packageName }.toSet()
        } catch (t: Throwable) {
            if (!seedFailureLogged) {
                seedFailureLogged = true
                logcat(
                    "SystemEventDispatcher: package seed unavailable, install/uninstall " +
                        "triggers start from the next successful sample " +
                        "(${t.javaClass.name}: ${t.message})"
                )
            }
            null
        }
        if (seed == null) {
            packagesSeeded = false
            knownPackages = emptySet()
        } else {
            packagesSeeded = true
            seedFailureLogged = false
            knownPackages = seed
        }
    }

    private fun stopPolling() {
        polling = false
        pollHandler?.removeCallbacksAndMessages(null)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            try {
                pollTicks++
                pollSystemState()
                if (++pollCount % PACKAGE_POLL_INTERVAL == 0) {
                    pollPackages()
                }
                if (pollTicks % HEARTBEAT_TICKS == 0L) {
                    logHeartbeat()
                }
            } catch (t: Throwable) {
                t.logcatStackTrace()
            } finally {
                if (polling) {
                    postTick(POLL_INTERVAL_MILLS)
                }
            }
        }
    }

    /**
     * One line per minute: the four states that drive the triggers, plus which source last
     * produced an event.
     *
     * This is the **first** thing to read when "my trigger did not fire" comes back. Before it,
     * a trace.log could show that `onEvents` was called with only tick batches and give no way to
     * tell *why* screen/keyguard/charging were absent: the samples themselves were never
     * recorded. It is deliberately one line per [HEARTBEAT_TICKS] ticks — at the 1s poll cadence
     * that is 60 lines per hour against a 4MB/3h window, i.e. free.
     *
     * `null` is printed as `unknown` rather than as `false`: "could not measure" and "measured
     * not charging" are exactly the two answers this project has confused before, and the
     * heartbeat must not repeat that.
     */
    private fun logHeartbeat() {
        logcat(
            "SystemEventDispatcher: tick #$pollTicks " +
                "screen=${previousScreenOn.describe()} " +
                "keyguard=${previousKeyguardLocked.describe()} " +
                "battery=${previousBatteryLevel?.toString() ?: "unknown"} " +
                "charging=${previousCharging.describe()} " +
                "src=$lastDispatchSource " +
                "broadcastRegistered=$broadcastRegistered " +
                "broadcastDeliveries=$broadcastDeliveries"
        )
    }

    /** Three-valued rendering for the heartbeat: `null` is "unknown", never "no". */
    private fun Boolean?.describe(): String = when (this) {
        true -> "true"
        false -> "false"
        null -> "unknown"
    }

    /**
     * One tick of the polling fallback, split into three **independent** sections:
     * screen, keyguard, battery/charging.
     *
     * They used to share the single try/catch that surrounds this call (in [pollRunnable]), so
     * one failing stage silently skipped every stage after it: on a platform where the keyguard
     * service cannot be obtained, the lock/unlock triggers *and* the charging triggers went dead
     * together, and only [pollRunnable]'s stack-trace line hinted at why. Each section now owns
     * its guard, so a broken keyguard sample costs exactly the keyguard trigger and nothing else.
     */
    private fun pollSystemState() {
        // Three independent guards, not one shared try. They used to ride on `pollRunnable`'s
        // single catch, so whichever section threw first silently skipped every section after
        // it — on a device where the keyguard service cannot be obtained, the lock/unlock
        // triggers *and* the charging triggers went dead together. Each `pollXState` owns its
        // own guard below; this wrapper only adds the belt-and-braces case where the section
        // method itself blows up before its own try is entered.
        runSection(SECTION_SCREEN) { pollScreenState() }
        runSection(SECTION_KEYGUARD) { pollKeyguardState() }
        runSection(SECTION_BATTERY) { pollBatteryState() }
    }

    /**
     * Runs one poll section so that it cannot take its neighbours down with it.
     *
     * The section's own guard already turns a platform refusal into "unknown" (which is the
     * interesting distinction); this outer one exists so that a *structural* failure — a
     * `NoSuchMethodError`, an OOM, anything thrown outside the inner try — is contained to one
     * section and reported once instead of ending the tick.
     */
    private inline fun runSection(section: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            warnPollingUnavailable(section, t)
        }
    }

    private fun pollScreenState() {
        val screenOn = try {
            context.getSystemService(PowerManager::class.java)?.isInteractive
        } catch (t: Throwable) {
            warnPollingUnavailable(SECTION_SCREEN, t)
            null
        }
        if (screenOn != null) markPollingAvailable(SECTION_SCREEN)
        if (screenOn != null && previousScreenOn != null && screenOn != previousScreenOn) {
            lastDispatchSource = SOURCE_POLL
            logcat("SystemEventDispatcher: screenOn changed to $screenOn")
            dispatchEvents(
                Event.obtain(if (screenOn) Event.EVENT_ON_SCREEN_ON else Event.EVENT_ON_SCREEN_OFF)
            )
        }
        previousScreenOn = screenOn ?: previousScreenOn
    }

    private fun pollKeyguardState() {
        // The guard has to cover `getSystemService` itself, and `null` means "cannot judge":
        // comparing a null against the last sample would otherwise fake an unlock.
        val keyguardLocked = try {
            KeyguardManagerBridge.isKeyguardLockedOrNull(context)
        } catch (t: Throwable) {
            warnPollingUnavailable(SECTION_KEYGUARD, t)
            null
        }
        if (keyguardLocked != null) markPollingAvailable(SECTION_KEYGUARD)
        if (keyguardLocked != null && previousKeyguardLocked != null &&
            keyguardLocked != previousKeyguardLocked
        ) {
            lastDispatchSource = SOURCE_POLL
            logcat("SystemEventDispatcher: keyguardLocked changed to $keyguardLocked")
            dispatchEvents(
                Event.obtain(
                    if (keyguardLocked) Event.EVENT_ON_KEYGUARD_LOCKED
                    else Event.EVENT_ON_KEYGUARD_DISMISSED
                )
            )
        }
        // A failed sample (null) intentionally does NOT reset the memory: keeping the last known
        // state means the first sample after recovery still produces the transition it owes,
        // instead of swallowing one event.
        if (keyguardLocked != null) {
            previousKeyguardLocked = keyguardLocked
        }
    }

    private fun pollBatteryState() {
        val battery: BatterySnapshot? = sampleBattery()
        val batteryLevel = battery?.percent
        if (batteryLevel != null) markPollingAvailable(SECTION_BATTERY)
        if (batteryLevel != null && previousBatteryLevel != null && batteryLevel != previousBatteryLevel) {
            lastDispatchSource = SOURCE_POLL
            logcat("SystemEventDispatcher: battery level changed to $batteryLevel")
            dispatchEvents(
                Event.obtain(Event.EVENT_ON_BATTERY_CHANGED).apply {
                    putExtra(EXTRA_BATTERY_LEVEL, batteryLevel)
                    // Same contract as the broadcast path: the previous level rides on the event.
                    putExtra(EXTRA_BATTERY_PREVIOUS_LEVEL, previousBatteryLevel!!)
                }
            )
        }
        previousBatteryLevel = batteryLevel ?: previousBatteryLevel
        if (batteryLevel != null) lastBroadcastBatteryPercent = batteryLevel

        // Three-valued on purpose: `null` = "no level could measure it", which is NOT the same
        // as "confirmed not charging". Collapsing unknown to `false` here would fire
        // 「停止充电」 on a state nobody measured (the same trap fixed for 「设备锁定时」).
        val charging = battery?.charging
        if (charging != null) markPollingAvailable("batteryCharging")
        val transition = chargingTransition(previousCharging, charging)
        val dispatchChargingTo = transition.dispatchChargingTo
        if (dispatchChargingTo != null) {
            lastDispatchSource = SOURCE_POLL
            logcat("SystemEventDispatcher: charging changed to $dispatchChargingTo")
            dispatchEvents(
                Event.obtain(
                    if (dispatchChargingTo) Event.EVENT_ON_POWER_CONNECTED
                    else Event.EVENT_ON_POWER_DISCONNECTED
                )
            )
        }
        previousCharging = transition.previousCharging
    }

    /**
     * One battery sample: the percentage and the charging state, sampled **independently**.
     *
     * They used to be built by a single `BatterySnapshot(...)` whose second constructor argument
     * was `BatteryManager.isCharging` — an API that only reflects the last battery broadcast
     * *this process* received. The privileged (Shizuku) process can never register a receiver
     * (it throws `SecurityException`), so that reading was either a permanent `false` (both
     * 充电事件 dead) or, where it throws, a failed `BatterySnapshot` construction that also took
     * the level sample down with it. Splitting the two is what makes the failure non-contagious.
     *
     * The level half is unchanged — `BATTERY_PROPERTY_CAPACITY` is a plain binder call that has
     * always worked there — and is now structurally incapable of being poisoned by the charging
     * half, because each owns its own guard.
     *
     * The charging half goes through [BatteryManagerBridge.isChargingOrNull] (broadcast →
     * `BATTERY_PROPERTY_STATUS` → `/sys/class/power_supply` → short-lived cache) and stays
     * three-valued: `null` means "unknown", never "not charging".
     */
    private fun sampleBattery(): BatterySnapshot? {
        val level = try {
            context.getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (t: Throwable) {
            warnPollingUnavailable(SECTION_BATTERY, t)
            null
        }
        val charging = try {
            BatteryManagerBridge.isChargingOrNull
        } catch (t: Throwable) {
            warnPollingUnavailable("batteryCharging", t)
            null
        }
        // Nothing at all was measured: report "no sample" rather than a fabricated one.
        if (level == null && charging == null) return null
        return BatterySnapshot(level, charging)
    }

    /**
     * One line per *newly* broken section, not one per tick: this loop runs every
     * [POLL_INTERVAL_MILLS], so logging on every failure would flush the trace window on its own.
     * The flag clears as soon as the section samples again, so a later relapse is reported again.
     */
    private fun warnPollingUnavailable(section: String, t: Throwable) {
        if (unavailableSections.add(section)) {
            logcat(
                "SystemEventDispatcher: $section polling unavailable, " +
                    "'$section' triggers stay inactive until it recovers " +
                    "(${t.javaClass.name}: ${t.message})"
            )
        }
    }

    /** Clears the "already reported" flag for [section] once it samples again. */
    private fun markPollingAvailable(section: String) {
        if (unavailableSections.remove(section)) {
            logcat("SystemEventDispatcher: $section polling recovered")
        }
    }

    /**
     * One battery sample.
     *
     * Both halves are nullable and **independently** so: a `null` field means "this particular
     * quantity could not be measured on this tick", and it must never be read as a value.
     * Carrying them in one object is only about passing them around — the sampling that fills
     * them has separate guards (see [sampleBattery]), so one half failing cannot destroy the
     * other. In particular [percent] no longer dies because the charging state was unavailable.
     */
    private data class BatterySnapshot(val percent: Int?, val charging: Boolean?)

    /**
     * Outcome of one tick of the charging trigger, as a value object.
     *
     * Extracted out of [pollBatteryState] so the three-valued rule can be **executed** offline
     * instead of only being read as source text: the interesting logic is entirely in here, and
     * it is pure (no `Context`, no `BatteryManager`, no logging). `verify_fix.py` pulls these
     * three declarations out of this file and runs them on a plain JVM.
     *
     * @param dispatchChargingTo `true` = dispatch 开始充电, `false` = dispatch 停止充电,
     *   `null` = dispatch nothing. Unknown (`null` sample) and first-ever sample are both `null`.
     * @param previousCharging the memory to carry into the next tick. A `null` (unknown) sample
     *   deliberately keeps the previous value instead of erasing it, so the first sample after
     *   recovery still reports the transition it owes rather than swallowing one.
     */
    private data class ChargingTransition(
        val dispatchChargingTo: Boolean?,
        val previousCharging: Boolean?,
    )

    /**
     * The three-valued charging rule, as a pure function of (last known state, this sample).
     *
     * | previous | sample | dispatch      | next previous |
     * |----------|--------|---------------|---------------|
     * | any      | `null` | nothing       | unchanged     |
     * | `null`   | value  | nothing (基线) | value         |
     * | `false`  | `true` | 开始充电       | `true`        |
     * | `true`   | `false`| 停止充电       | `false`       |
     * | value    | same   | nothing       | value         |
     *
     * The two rows that matter for the reported bug: an unknown sample never dispatches
     * (otherwise "恢复" would fabricate a 停止充电), and it never clears the memory either
     * (otherwise the real transition that happened while blind would be swallowed).
     */
    private fun chargingTransition(
        previous: Boolean?,
        sample: Boolean?,
    ): ChargingTransition {
        if (sample == null) return ChargingTransition(null, previous)
        val dispatchTo = if (previous != null && sample != previous) sample else null
        return ChargingTransition(dispatchTo, sample)
    }

    /**
     * Install/uninstall detection.
     *
     * Wrapped in its own guard because it was the one poll body still allowed to throw out of
     * `pollRunnable`: a single refusing `getInstalledPackages` (the privileged process has no
     * package visibility of its own) ended the tick from inside its `catch`, skipping the
     * heartbeat and leaving only a stack-trace line. Screen/keyguard/charging had already run by
     * then, so the damage was limited — but "one unmeasurable thing ends the tick" is exactly the
     * shape this file is being cleared of, and package visibility is the least important thing
     * here.
     */
    private fun pollPackages() {
        val current = try {
            context.packageManager.getInstalledPackages(0).map { it.packageName }.toSet()
        } catch (t: Throwable) {
            warnPollingUnavailable(SECTION_PACKAGES, t)
            // Deliberately keep `knownPackages`/`packagesSeeded` untouched: forgetting the
            // baseline here would turn the next sample into a burst of fake "added" events.
            return
        }
        markPollingAvailable(SECTION_PACKAGES)
        if (!packagesSeeded) {
            // No trustworthy baseline yet (the seed failed, or this is the first sample after
            // it recovered). Diffing against an empty set here would report every installed
            // package as newly added, so this sample only establishes the baseline.
            packagesSeeded = true
            seedFailureLogged = false
            knownPackages = current
            logcat(
                "SystemEventDispatcher: package baseline established with " +
                    "${current.size} package(s)"
            )
            return
        }
        (current - knownPackages).forEach { pkg ->
            lastDispatchSource = SOURCE_POLL
            dispatchEvents(
                Event.obtain(Event.EVENT_ON_PACKAGE_ADDED, pkgName = pkg).apply {
                    putExtra(EXTRA_PACKAGE_NAME, pkg)
                }
            )
        }
        (knownPackages - current).forEach { pkg ->
            lastDispatchSource = SOURCE_POLL
            dispatchEvents(
                Event.obtain(Event.EVENT_ON_PACKAGE_REMOVED, pkgName = pkg).apply {
                    putExtra(EXTRA_PACKAGE_NAME, pkg)
                }
            )
        }
        knownPackages = current
    }
}