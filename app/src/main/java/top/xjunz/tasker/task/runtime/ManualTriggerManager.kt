/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import android.os.Handler
import android.os.Looper
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.app
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.engine.applet.util.forEachApplet
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.task.applet.criterion.ManualTriggerFilter
import top.xjunz.tasker.task.applet.overlay.BubblePosition
import top.xjunz.tasker.task.applet.overlay.ManualTriggerBubbleOverlay
import kotlin.math.abs

/**
 * Drives the manual-trigger bubbles by polling the foreground package once per
 * second. Shows one bubble per matching task, each displaying the first
 * character of the task name.
 *
 * Bubble placement is anchored on a stored ratio (see [BubblePosition]) rather than a fixed
 * pixel offset, so rotating the device does not push every bubble into a corner.
 *
 * @author xjunz 2024/11/10
 */
class ManualTriggerManager(
    private val looper: Looper,
    private val getTasks: () -> List<XTask>,
    private val getCurrentPackage: () -> String?,
    private val dispatch: (pkg: String, taskId: Long) -> Unit
) {

    companion object {
        private const val POLL_INTERVAL_MILLS = 1_000L

        /**
         * Gap between stacked bubbles, in dp. It used to be a bare `75` that was added to a dp
         * bubble size, mixing units; keeping both in dp makes the gap density-independent.
         */
        private const val BUBBLE_SPACING_DP = 25
    }

    private val handler: Handler by lazy { Handler(looper) }

    private var started = false

    private var lastMatchedTasks: List<XTask>? = null

    private val overlays: MutableList<ManualTriggerBubbleOverlay> = mutableListOf()

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            try {
                tick()
            } catch (t: Throwable) {
                logcat("ManualTriggerManager: poll failed - ${t.message}")
            } finally {
                if (started) handler.postDelayed(this, POLL_INTERVAL_MILLS)
            }
        }
    }

    private fun getMatchingTasks(pkg: String): List<XTask> {
        return getTasks().filter { task ->
            task.flow?.let { flow ->
                var matched = false
                flow.forEachApplet { applet ->
                    if (applet is ManualTriggerFilter) {
                        val target = applet.values.values.firstOrNull()?.toString()
                        if (target.isNullOrBlank() || target == pkg) {
                            matched = true
                            return@forEachApplet true
                        }
                    }
                    false
                }
                matched
            } ?: false
        }
    }

    private fun tick() {
        val pkg = runCatching { getCurrentPackage() }.getOrNull()
        if (pkg == null) {
            // Only log when we actually hide something; the steady "pkg null,
            // nothing shown" state would otherwise flood trace.log every second.
            if (overlays.isNotEmpty()) {
                logcat("ManualTriggerManager: pkg is null, hiding all overlays")
                hideAll()
                lastMatchedTasks = null
            }
            return
        }

        val allTasks = getTasks()
        val matchedTasks = getMatchingTasks(pkg)

        // The steady state (same pkg, same matched set, same overlay count) is
        // the common per-second case; skip the detail logs to keep trace.log
        // from being flooded with pointless polling output.
        if (matchedTasks == lastMatchedTasks && overlays.size == matchedTasks.size) {
            return
        }
        lastMatchedTasks = matchedTasks

        logcat("ManualTriggerManager: state change pkg=$pkg matched=${matchedTasks.size} tasks=${allTasks.map { "${it.title}(${it.checksum})" }}")
        logcat("ManualTriggerManager: updating overlays, matchedTasks=${matchedTasks.size} currentOverlays=${overlays.size}")

        if (matchedTasks.isEmpty()) {
            logcat("ManualTriggerManager: matchedTasks is empty, hiding all")
            hideAll()
            return
        }

        // Hide excess overlays
        while (overlays.size > matchedTasks.size) {
            val removed = overlays.removeAt(overlays.size - 1)
            removed.destroy()
            logcat("ManualTriggerManager: destroyed excess overlay, remaining=${overlays.size}")
        }

        // Update labels and positions for remaining overlays
        for ((i, overlay) in overlays.withIndex()) {
            if (i < matchedTasks.size) {
                val task = matchedTasks[i]
                val label = task.title.firstOrNull()?.toString() ?: "?"
                val taskId = task.checksum
                overlay.updateLabel(label, taskId, i)
            }
        }

        // Show new overlays
        while (overlays.size < matchedTasks.size) {
            val task = matchedTasks[overlays.size]
            val label = task.title.firstOrNull()?.toString() ?: "?"
            val taskId = task.checksum
            val index = overlays.size
            val bubbleSize = Preferences.manualTriggerBubbleSize
            val overlay = ManualTriggerBubbleOverlay(
                looper = looper,
                label = label,
                taskId = taskId,
                bubbleIndex = index,
                stackStepPx = stackStepPx(),
                bubbleSize = bubbleSize,
                onTap = { pkg, tid -> onBubbleTapped(pkg, tid) },
                onPositionChanged = { x, y ->
                    val found = overlays.firstOrNull { it.taskId == taskId }
                    if (found != null) {
                        handleBubbleMoved(found, x, y)
                    }
                }
            )
            overlay.show(pkg)
            overlays.add(overlay)
            
            // Check if new bubble overlaps with existing bubbles, auto-arrange if so
            handler.postDelayed({
                val newOverlay = overlays.firstOrNull { it.taskId == taskId }
                if (newOverlay != null && overlays.size >= 2) {
                    // Simulate a "move" to trigger snap detection
                    val newX = newOverlay.currentX
                    val newY = newOverlay.currentY
                    handleBubbleMoved(newOverlay, newX, newY)
                }
            }, 100)
            
            logcat("ManualTriggerManager: added overlay for task=$label taskId=$taskId index=$index size=$bubbleSize")
        }

        logcat("ManualTriggerManager: tick complete, overlays=${overlays.size} matched=${matchedTasks.size}")
    }

    /** Density-independent gap between stacked bubbles, in px, from the dp constant. */
    private fun stackStepPx(): Int {
        val density = runCatching { app.resources.displayMetrics.density }.getOrDefault(1f)
        return (BUBBLE_SPACING_DP * density).toInt()
    }

    private fun hideAll() {
        overlays.forEach { it.destroy() }
        overlays.clear()
    }

    /**
     * Re-anchor every live bubble for the current screen size.
     *
     * Called when the configuration changes (rotation, split-screen resize). Recomputing from
     * the stored ratio — instead of nudging the old pixels — is what stops the whole stack from
     * being clamped against the new, much shorter edge and collapsing into a corner.
     *
     * Positions are re-derived from [Preferences], so a rotation that arrives before the user
     * ever dragged a bubble still lands on the default anchor rather than on stale pixels.
     */
    fun repositionAll() {
        if (overlays.isEmpty()) return
        logcat("ManualTriggerManager: repositioning ${overlays.size} bubbles for new screen size")
        // The short-circuit in tick() would skip a state that only changed by geometry, so the
        // matched-set cache is dropped to force a full recompute on the next poll.
        lastMatchedTasks = null
        overlays.forEach { it.reposition() }
    }

    fun start() {
        if (started) return
        started = true
        lastMatchedTasks = null
        handler.post(pollRunnable)
    }

    fun stop() {
        started = false
        handler.removeCallbacks(pollRunnable)
        hideAll()
    }

    private fun onBubbleTapped(pkg: String?, taskId: Long) {
        val current = pkg ?: getCurrentPackage() ?: return
        logcat("ManualTriggerManager: bubble tapped in $current taskId=$taskId")
        dispatch(current, taskId)
    }

    private fun handleBubbleMoved(movedOverlay: ManualTriggerBubbleOverlay, newX: Int, newY: Int) {
        if (overlays.size < 2) return

        val movedSize = movedOverlay.size

        // Find all bubbles in the attraction range (including the moved one)
        val snappedGroup = mutableListOf(movedOverlay)
        for (other in overlays) {
            if (other == movedOverlay) continue

            val otherSize = other.size
            val dx = abs(newX - other.currentX)
            val dy = abs(newY - other.currentY)

            // If bubble is close (within attraction range)
            // Use 3x bubble size as threshold to detect nearby groups
            val attractionThreshold = movedSize * 3 + otherSize * 3
            if (dx < attractionThreshold && dy < attractionThreshold) {
                snappedGroup.add(other)
            }
        }

        if (snappedGroup.size < 2) return

        logcat("ManualTriggerManager: attraction group detected, ${snappedGroup.size} bubbles")

        // Decide which side to snap to based on moved bubble position
        // With Gravity.END, x is distance from right edge, so small x = right side
        val screenWidth = BubblePosition.screenBounds(app).x
        val maxX = (screenWidth - movedSize).coerceAtLeast(1)
        val isRightSide = newX < maxX / 2
        val baseX = if (isRightSide) 0 else maxX

        // Keep moved bubble at its position, arrange others around it
        val movedY = movedOverlay.currentY

        // Position moved bubble
        movedOverlay.setPosition(baseX, movedY)

        // Separate others into above and below moved bubble
        val others = snappedGroup.filter { it != movedOverlay }
        val above = others.filter { it.currentY < movedY }.sortedByDescending { it.currentY }
        val below = others.filter { it.currentY >= movedY }.sortedBy { it.currentY }

        val spacing = stackStepPx()

        // Position above bubbles (stacking upwards from moved bubble)
        var currentY = movedY - movedSize - spacing
        for (overlay in above) {
            val overlaySize = overlay.size
            overlay.setPosition(baseX, currentY)
            currentY -= (overlaySize + spacing)
        }

        // Position below bubbles (stacking downwards from moved bubble)
        currentY = movedY + movedSize + spacing
        for (overlay in below) {
            val overlaySize = overlay.size
            overlay.setPosition(baseX, currentY)
            currentY += (overlaySize + spacing)
        }

        logcat("ManualTriggerManager: snapped ${snappedGroup.size} bubbles to vertical stack at x=$baseX (${if (isRightSide) "right" else "left"}) movedY=$movedY")
    }

    fun destroy() = stop()
}