/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.flow

import android.view.accessibility.AccessibilityNodeInfo
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.engine.runtime.TaskScopedMemory
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.service.uiAutomation
import top.xjunz.tasker.service.uiDevice
import top.xjunz.tasker.uiautomator.CoroutineUiObject

/**
 * @author xjunz 2023/09/15
 */
abstract class PerformActionIfUiObjectExistsInCurrentWindow : ContainsUiObject() {

    final override var isInvertible: Boolean = false

    abstract val isCriterionSpecified: Boolean

    override val minSize: Int
        get() = if (isCriterionSpecified) 0 else super.minSize

    override val maxSize: Int
        get() = if (isCriterionSpecified) 0 else super.maxSize

    final override val supportsAnywayRelation: Boolean = true

    /**
     * A stable key identifying this flow instance inside the task's "already acted on" records.
     *
     * Same idea as [top.xjunz.tasker.engine.applet.base.OncePerPage]'s marker: an object identity
     * that is unique per applet instance and lives exactly as long as the task tree that owns it.
     */
    private val marker = Any()

    protected abstract suspend fun performActionIfFound(
        runtime: TaskRuntime,
        target: CoroutineUiObject
    )

    protected open fun processResult(origin: AppletResult): AppletResult {
        return origin
    }

    final override fun getUiObjectSearchRoot(runtime: TaskRuntime): AccessibilityNodeInfo? {
        return uiAutomation.rootInActiveWindow
    }

    override suspend fun matchUiObject(node: AccessibilityNodeInfo, runtime: TaskRuntime): Boolean {
        return super.matchUiObject(node, runtime)
    }

    /**
     * Whether this launch was admitted purely by `contentChanged` (当 → 「处于应用程序内」).
     *
     * That trigger fires dozens of times per second while a screen animates, which is exactly why
     * the same click used to happen over and over. Deduplication is deliberately **not** applied to
     * any other trigger: entering a package, a tick or a notification is a real new occurrence, and
     * its action must run every time control reaches it.
     *
     * [XTask.throttleEventTypeOf] already answers "is this batch nothing but content changes?" for
     * the throttle, so that answer is reused here instead of inventing a second rule. A `null`
     * batch (manual launch, unknown origin) is not a content-changed round and stays on the legacy
     * path — "unknown" must never be read as "deduplicate".
     */
    private fun isContentChangedRound(runtime: TaskRuntime): Boolean {
        return XTask.throttleEventTypeOf(runtime.events) == Event.EVENT_ON_CONTENT_CHANGED
    }

    /**
     * A stable identity for "which control, in which described state, am I looking at".
     *
     * Only descriptive fields are used. Bounds/coordinates are deliberately excluded: they jitter
     * by a pixel or two between layout passes, and a fingerprint that changed on every refresh
     * would defeat the whole purpose.
     */
    private fun fingerprintOf(node: AccessibilityNodeInfo): String {
        return runCatching {
            val pkg = node.packageName?.toString() ?: ""
            val cls = node.className?.toString() ?: ""
            val viewId = node.viewIdResourceName ?: ""
            val text = node.text?.toString() ?: ""
            val desc = node.contentDescription?.toString() ?: ""
            "$pkg|$cls|$viewId|$text|$desc"
        }.getOrElse { "<unreadable>" }
    }

    final override suspend fun applyFlow(runtime: TaskRuntime): AppletResult {
        val result = super.applyFlow(runtime)
        if (!isContentChangedRound(runtime)) {
            // Legacy path, unchanged: every reach counts as a new occurrence.
            if (result.isSuccessful) {
                val node = requireNotNull(matchedNode)
                performActionIfFound(runtime, uiDevice.wrapUiObject(node))
            }
            return processResult(result)
        }
        // Records live in the task's own registry, so they survive both the runtime pool and the
        // per-launch `clearValues()` while being released together with the task itself.
        val acted = TaskScopedMemory.slot(runtime, CONTENT_STATE_MEMORY_KEY) {
            HashMap<Any, String>()
        }
        if (!result.isSuccessful) {
            // This round ran but the target is not in the expected state (or is not on screen at
            // all). Forgetting the record here is what makes the *next* appearance act again —
            // without it, a task that switched something off once could never switch it off twice.
            if (acted.remove(marker) != null) {
                logcat(
                    "ContentStateDedup: forgot last target (no match) " +
                            "applet=${javaClass.simpleName}"
                )
            }
            return processResult(result)
        }
        val node = requireNotNull(matchedNode)
        val fingerprint = fingerprintOf(node)
        if (fingerprint == acted[marker]) {
            // Same control, same described state: the page content is still churning, but nothing
            // about the target changed since it was acted on, so do not repeat the action. The
            // match itself stays successful, so downstream referents keep working; only the side
            // effect is withheld.
            logcat(
                "ContentStateDedup: skipped repeated action applet=${javaClass.simpleName} " +
                        "target=$fingerprint"
            )
            return processResult(result)
        }
        performActionIfFound(runtime, uiDevice.wrapUiObject(node))
        // Recorded only after the action really ran, so an exception leaves it unrecorded and the
        // next round retries instead of silently swallowing the target.
        acted[marker] = fingerprint
        logcat(
            "ContentStateDedup: performed action applet=${javaClass.simpleName} " +
                    "target=$fingerprint"
        )
        return processResult(result)
    }

    private companion object {
        /**
         * Registry slot holding this task's "already acted on this control state" records. One slot
         * for all instances of this action type, keyed inside by [marker], keeps every instance's
         * record alive across launches while the whole thing is still released with the task; see
         * [TaskScopedMemory].
         */
        const val CONTENT_STATE_MEMORY_KEY = 0x43684445 // "ChDE"
    }
}
