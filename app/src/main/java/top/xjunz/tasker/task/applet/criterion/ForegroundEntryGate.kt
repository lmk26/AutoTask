/*
 * Copyright (c) 2026 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.os.SystemClock
import top.xjunz.tasker.engine.runtime.Event
import top.xjunz.tasker.engine.runtime.ForegroundEntryState
import top.xjunz.tasker.engine.runtime.TaskRuntime
import top.xjunz.tasker.service.currentService
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper

internal suspend fun TaskRuntime.observeForegroundEntry(
    observation: TaskRuntime.CurrentAppObservationBatch = captureCurrentAppObservationBatch()
): ForegroundEntryState.Snapshot {
    if (!isCurrentAppObservationBatch(observation)) return ForegroundEntryState.Snapshot.EMPTY
    val snapshot = foregroundEntryMemo.observe { memoIsCurrentBatch ->
        val isCurrentBatch = { memoIsCurrentBatch() && isCurrentAppObservationBatch(observation) }
        val batch = observation.events
        val signals = batch?.mapNotNull { event ->
            if (event.type != Event.EVENT_ON_PACKAGE_ENTERED
                && event.type != Event.EVENT_ON_PACKAGE_EXITED
            ) return@mapNotNull null
            val component = event.componentInfo
            val pkg = component.packageName?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            ForegroundEntryState.Signal(
                event.type == Event.EVENT_ON_PACKAGE_ENTERED,
                ForegroundEntryState.Foreground(pkg, component.activityName, component.paneTitle),
                event.timestamp
            )
        } ?: emptyList()
        // Read the clock exactly when the strict-live sample is taken, so the barrier orders
        // signals against this observation only. 0 propagates as "unknown" and never advances it.
        var liveSampledAt = 0L
        observation.task.foregroundEntryState.observe(signals, isCurrentBatch, batch, { liveSampledAt }) query@ {
            // getCurrentPackage may fall back to a stale dispatcher package. Only a known
            // active root is live; a missing root leaves genuine enter/exit signals usable.
            val pkg = runCatching {
                currentService.uiAutomatorBridge.uiAutomation.rootInActiveWindow
                    ?.packageName?.toString()
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@query null
            val sampledAt = SystemClock.uptimeMillis()
            val cached = runCatching { currentService.getCurrentComponentInfo() }.getOrNull()
                ?.takeIf { it.packageName == pkg }
            liveSampledAt = sampledAt
            ForegroundEntryState.Foreground(pkg, cached?.activityName, cached?.paneTitle)
        }
    }
    // A reset can happen before memo's cached path too: never return another batch's entry.
    return if (rememberCurrentAppObservation(observation, snapshot)) snapshot
    else ForegroundEntryState.Snapshot.EMPTY
}

/** An entered-event fallback is not a live root and must not calibrate current_app. */
internal fun ForegroundEntryState.Snapshot.liveForeground(): ForegroundEntryState.Foreground? {
    return foreground?.takeIf { livePackage != null && it.packageName == livePackage }
}

internal fun ForegroundEntryState.Foreground.asComponentInfoWrapper(): ComponentInfoWrapper {
    return ComponentInfoWrapper(packageName, activityName, paneTitle)
}
