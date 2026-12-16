/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.app.KeyguardManager
import android.content.Context
import top.xjunz.shared.trace.logcat

/**
 * The single guarded path to [KeyguardManager].
 *
 * On some platforms — reported on Android 17 — asking for this service from a process that is
 * not a regular app process (the Shizuku/root automation process is exactly that) throws *before*
 * `isKeyguardLocked` is ever reached. The guard therefore has to wrap `getSystemService` itself,
 * not the method call: `runCatching { km?.isKeyguardLocked }` does not help when `km` cannot even
 * be obtained.
 *
 * Two unrelated callers need the same fact — the polled lock/unlock triggers
 * (`SystemEventDispatcher`) and the 「设备锁定」 condition (`KeyguardLockedCriterion`) — and both
 * need "cannot judge" instead of an exception, so the access lives here instead of being
 * duplicated (and diverging) at each call site. The platform instance is deliberately **not**
 * cached: a failure that later recovers must be able to recover.
 *
 * @author xjunz 2026/12/11
 */
object KeyguardManagerBridge {

    /**
     * Set while the most recent sample failed. The system poll runs once per second, so an
     * unconditional log line here would flush the 3h trace window within minutes.
     */
    @Volatile
    private var unavailableLogged = false

    /**
     * Whether the keyguard is currently up, or `null` when this process cannot find out.
     *
     * `null` is a **third state**, deliberately distinct from `false`: callers must read it as
     * "unknown" (no trigger fires, no condition matches), never as "unlocked". Collapsing the two
     * would make an inverted condition (`如果 不是 设备锁定时`) match on a device we merely failed
     * to sample.
     *
     * @param context the caller's context; when omitted the shared [ContextBridge] one is used,
     *   so callers already holding a context (the poll loop) avoid building another one.
     */
    fun isKeyguardLockedOrNull(context: Context? = null): Boolean? {
        val sample = runCatching {
            (context ?: ContextBridge.getContext())
                .getSystemService(KeyguardManager::class.java)?.isKeyguardLocked
        }
        val failure = sample.exceptionOrNull()
        if (failure != null) {
            if (!unavailableLogged) {
                unavailableLogged = true
                // This is the line an exported log needs: it explains a `keyguardLocked` trigger
                // or a 「设备锁定」 condition that never fires, without naming a cause we cannot
                // verify from here.
                logcat(
                    "KeyguardManagerBridge: keyguard state unavailable in this process, " +
                        "lock/unlock triggers and the locked condition stay inactive until it " +
                        "recovers (${failure.javaClass.name}: ${failure.message})"
                )
            }
            return null
        }
        if (unavailableLogged) {
            unavailableLogged = false
            logcat("KeyguardManagerBridge: keyguard state available again")
        }
        // A null service means the platform reports no keyguard manager at all; that is still
        // "we cannot answer am I locked right now", so it stays null rather than becoming false.
        return sample.getOrNull()
    }
}
