/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.overlay

import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.OverlayManualTriggerBubbleBinding
import top.xjunz.tasker.service.A11yAutomatorService
import kotlin.math.abs

/**
 * A draggable bubble shown while the user is inside the configured app.
 * Tapping it invokes [onTap] to dispatch the manual-trigger event.
 *
 * Uses TYPE_ACCESSIBILITY_OVERLAY with the A11yAutomatorService context,
 * which does not require SYSTEM_ALERT_WINDOW permission — only the
 * accessibility service permission.
 *
 * The window is anchored with `Gravity.TOP or Gravity.END`, so its `x` is the distance from the
 * RIGHT edge. Because of that the drag position is persisted as a *ratio* of the available
 * range (see [BubblePosition]); raw pixels would mean a different spot on every screen shape
 * and push the bubble into a corner after rotation.
 *
 * @author xjunz 2024/11/10
 */
class ManualTriggerBubbleOverlay(
    private val looper: Looper,
    var label: String,
    var taskId: Long,
    /** Slot of this bubble in the vertical stack; see [stackStepPx]. */
    private var bubbleIndex: Int = 0,
    /** Distance in px between two slots of the stack. */
    private val stackStepPx: Int = 0,
    private val bubbleSize: Int = DEFAULT_SIZE,
    private val onTap: (pkg: String?, taskId: Long) -> Unit,
    private val onPositionChanged: ((x: Int, y: Int) -> Unit)? = null
) {

    private var destroyed = false

    private val handler: Handler by lazy { Handler(looper) }

    private val context: ContextThemeWrapper by lazy {
        ContextThemeWrapper(A11yAutomatorService.require(), R.style.AppTheme)
    }

    private val windowManager: WindowManager by lazy {
        context.getSystemService(WindowManager::class.java)
    }

    private var rootView: View? = null

    private var binding: OverlayManualTriggerBubbleBinding? = null

    private val layoutParams: WindowManager.LayoutParams by lazy {
        WindowManager.LayoutParams().apply {
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            format = PixelFormat.TRANSLUCENT
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.END
            x = savedX
            y = savedY
        }
    }

    /** Last px actually applied to the window; mirrors [layoutParams] for readers off the UI thread. */
    private var savedX: Int = 0
    private var savedY: Int = 0
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f
    private var isDragging: Boolean = false

    /** `Preferences.bubbleLocked`, sampled per gesture so a drag never flip-flops mid-swipe. */
    private var lockedForGesture: Boolean = false

    val currentX: Int get() = savedX
    val currentY: Int get() = savedY
    val size: Int get() = bubbleSize

    private val isRightAligned = true

    val isShown: Boolean
        get() = rootView?.isAttachedToWindow == true

    /** Bubble footprint in px at the current density. */
    private fun sizePx(): Int {
        val density = context.resources.displayMetrics.density
        return (bubbleSize * density).toInt().coerceAtLeast(1)
    }

    /**
     * Ratio offset added per stack slot, expressed against the current usable height.
     *
     * A slot is a full bubble plus one gap: stepping by the gap alone would stack the bubbles
     * on top of each other instead of below one another.
     */
    private fun stackStepRatio(maxY: Int): Float {
        if (maxY <= 0) return 0f
        val step = sizePx() + stackStepPx
        if (step <= 0) return 0f
        return step.toFloat() / maxY.toFloat()
    }

    /**
     * The group anchor in `0..1`: the stored ratio, or a legacy default when nothing was saved
     * yet (`bubbleRelX < 0` means "never saved").
     *
     * `x` counts from the right edge because of `Gravity.END`; `0` therefore is "hugging the
     * right edge", which is where the bubble used to start.
     */
    private fun anchorRatio(): Pair<Float, Float> {
        val storedX = Preferences.bubbleRelX
        val storedY = Preferences.bubbleRelY
        val x = if (storedX.isFinite() && storedX >= 0f) storedX else DEFAULT_REL_X
        val y = if (storedY.isFinite() && storedY >= 0f) storedY else DEFAULT_REL_Y
        return x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
    }

    /**
     * Recompute this bubble's window position from the stored ratio for the *current* screen.
     *
     * Called from [show], [updateLabel] and [reposition], which is also the fallback for devices
     * that never deliver `onConfigurationChanged` (Android 7.1 in particular): every path that
     * can put the bubble on screen re-reads the metrics instead of trusting a cached size.
     */
    private fun applyRatioPosition() {
        val px = sizePx()
        val metrics = BubblePosition.metrics(context, px)
        val (relX, relY) = anchorRatio()
        val y = relY + bubbleIndex * stackStepRatio(metrics.maxY)
        val newX = BubblePosition.toPx(relX, metrics.maxX)
        val newY = BubblePosition.toPx(y, metrics.maxY)
        if (layoutParams.width != px) layoutParams.width = px
        if (layoutParams.height != px) layoutParams.height = px
        layoutParams.x = newX
        layoutParams.y = newY
        savedX = newX
        savedY = newY
    }

    fun show(pkg: String) {
        if (destroyed) return
        if (A11yAutomatorService.get() == null) {
            logcat("ManualTriggerBubbleOverlay: A11y service not available, cannot show")
            return
        }
        handler.post {
            if (destroyed || isShown) return@post
            val b = OverlayManualTriggerBubbleBinding.inflate(
                LayoutInflater.from(context)
            )
            binding = b
            rootView = b.root
            b.tvLabel.text = label
            val sizePx = sizePx()
            // Resolve x/y for the CURRENT screen (rotation may have happened while hidden).
            applyRatioPosition()
            val tvParams = b.tvLabel.layoutParams ?: android.view.ViewGroup.LayoutParams(sizePx - 16, sizePx - 16)
            b.tvLabel.layoutParams = tvParams.apply {
                width = sizePx - 16
                height = sizePx - 16
            }
            b.tvLabel.setTextSize(bubbleSize * 0.4f)

            // Custom touch handling on tvLabel
            b.tvLabel.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        b.tvLabel.parent?.requestDisallowInterceptTouchEvent(true)
                        downX = event.rawX
                        downY = event.rawY
                        touchDownX = event.rawX
                        touchDownY = event.rawY
                        isDragging = false
                        lockedForGesture = Preferences.bubbleLocked
                        // Press feedback: shrink + dim (more pronounced).
                        b.tvLabel.animate().scaleX(0.8f).scaleY(0.8f).alpha(0.7f)
                            .setDuration(70).start()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val deltaX = event.rawX - downX
                        val deltaY = event.rawY - downY
                        downX = event.rawX
                        downY = event.rawY
                        if (!isDragging) {
                            val totalDistX = abs(event.rawX - touchDownX)
                            val totalDistY = abs(event.rawY - touchDownY)
                            if (totalDistX > 10 || totalDistY > 10) {
                                isDragging = true
                                // Dragging is not a tap: restore the pressed scale.
                                b.tvLabel.animate().scaleX(1f).scaleY(1f).alpha(1f)
                                    .setDuration(100).start()
                            }
                        }
                        // A locked bubble still marks the gesture as a drag (so a swipe never
                        // fires the tap), it just refuses to move the window.
                        if (isDragging && !lockedForGesture) {
                            val lp = layoutParams
                            val metrics = BubblePosition.metrics(context, sizePx())
                            // With Gravity.END, x increases away from right edge
                            val rawX = lp.x + if (isRightAligned) -deltaX.toInt() else deltaX.toInt()
                            lp.x = BubblePosition.clampPx(rawX, metrics.maxX)
                            lp.y = BubblePosition.clampPx(lp.y + deltaY.toInt(), metrics.maxY)
                            savedX = lp.x
                            savedY = lp.y
                            try {
                                windowManager.updateViewLayout(b.root, lp)
                            } catch (_: Throwable) {}
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            // Tap: play a punchy pulse (0.8 -> 1.3 -> 1.0) so
                            // the click is clearly visible.
                            android.animation.ObjectAnimator.ofPropertyValuesHolder(
                                b.tvLabel,
                                android.animation.PropertyValuesHolder.ofFloat("scaleX", 0.8f, 1.3f, 1f),
                                android.animation.PropertyValuesHolder.ofFloat("scaleY", 0.8f, 1.3f, 1f),
                                android.animation.PropertyValuesHolder.ofFloat("alpha", 0.7f, 1f)
                            ).apply {
                                duration = 280
                                interpolator = android.view.animation.DecelerateInterpolator()
                                start()
                            }
                            // Haptic feedback on tap.
                            val vibrator = context.getSystemService(android.content.Context.VIBRATOR_SERVICE)
                                as? android.os.Vibrator
                            if (vibrator != null && vibrator.hasVibrator()) {
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                    vibrator.vibrate(
                                        android.os.VibrationEffect.createOneShot(
                                            30, android.os.VibrationEffect.DEFAULT_AMPLITUDE
                                        )
                                    )
                                } else {
                                    @Suppress("DEPRECATION")
                                    vibrator.vibrate(30)
                                }
                            }
                            logcat("ManualTriggerBubbleOverlay: tapped in $pkg taskId=$taskId")
                            handler.post { onTap(pkg, taskId) }
                        } else {
                            // Drag end: just restore scale, no pulse.
                            b.tvLabel.animate().scaleX(1f).scaleY(1f).alpha(1f)
                                .setDuration(100).start()
                            savedX = layoutParams.x
                            savedY = layoutParams.y
                            if (!lockedForGesture) persistPosition()
                            onPositionChanged?.invoke(savedX, savedY)
                        }
                        true
                    }
                    else -> false
                }
            }
            runCatching {
                windowManager.addView(b.root, layoutParams)
                logcat("ManualTriggerBubbleOverlay: shown at (${layoutParams.x},${layoutParams.y}) label=$label")
            }.onFailure {
                logcat("ManualTriggerBubbleOverlay: addView failed - ${it.message}")
            }
        }
    }

    /**
     * Store the current position as ratios so it survives rotation, rebuilds and app switches.
     *
     * Only the *group anchor* is stored: this bubble's own ratio minus its own stack offset, so
     * dragging the 2nd bubble of a stack still records the right anchor for the whole group.
     */
    private fun persistPosition() {
        val metrics = BubblePosition.metrics(context, sizePx())
        val relX = BubblePosition.toRatio(layoutParams.x, metrics.maxX)
        val stepRatio = stackStepRatio(metrics.maxY)
        val relY = (BubblePosition.toRatio(layoutParams.y, metrics.maxY) - bubbleIndex * stepRatio)
            .coerceIn(0f, 1f)
        Preferences.bubbleRelX = relX
        Preferences.bubbleRelY = relY
        logcat("ManualTriggerBubbleOverlay: position saved relX=$relX relY=$relY")
    }

    fun updateLabel(newLabel: String, newTaskId: Long, newBubbleIndex: Int) {
        if (destroyed) return
        label = newLabel
        taskId = newTaskId
        handler.post {
            if (destroyed) return@post
            val b = binding ?: return@post
            b.tvLabel.text = newLabel
            bubbleIndex = newBubbleIndex
            // Re-resolve against the current screen instead of trusting the previous px.
            applyRatioPosition()
            try {
                if (rootView != null && rootView!!.isAttachedToWindow) {
                    windowManager.updateViewLayout(rootView!!, layoutParams)
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Re-apply the stored ratio to the current screen size. Invoked on configuration changes and
     * by the manager when the screen may have rotated without a callback reaching us.
     */
    fun reposition() {
        if (destroyed) return
        handler.post {
            if (destroyed) return@post
            applyRatioPosition()
            try {
                if (rootView != null && rootView!!.isAttachedToWindow) {
                    windowManager.updateViewLayout(rootView!!, layoutParams)
                }
            } catch (_: Throwable) {}
        }
    }

    fun setPosition(x: Int, y: Int) {
        if (destroyed) return
        handler.post {
            if (destroyed) return@post
            val metrics = BubblePosition.metrics(context, sizePx())
            layoutParams.x = BubblePosition.clampPx(x, metrics.maxX)
            layoutParams.y = BubblePosition.clampPx(y, metrics.maxY)
            savedX = layoutParams.x
            savedY = layoutParams.y
            try {
                if (rootView != null && rootView!!.isAttachedToWindow) {
                    windowManager.updateViewLayout(rootView!!, layoutParams)
                }
            } catch (_: Throwable) {}
        }
    }

    fun hide() {
        handler.post {
            if (destroyed) return@post
            val view = rootView ?: return@post
            try {
                if (view.isAttachedToWindow) {
                    windowManager.removeView(view)
                }
            } catch (_: Throwable) {}
            rootView = null
            binding = null
        }
    }

    fun destroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        val view = rootView
        if (view != null && view.isAttachedToWindow) {
            try { windowManager.removeView(view) } catch (_: Throwable) {}
        }
        rootView = null
        binding = null
    }

    companion object {
        /**
         * Default anchor when nothing has been saved yet: the old pixel constants expressed as
         * ratios. `START_Y = 1000` on a 1080x1920 portrait screen with a 108px bubble left
         * ~1812px of travel (~0.55), and x sat on the right edge (0 = right under
         * `Gravity.END`). Kept as ratios so the very first run on a landscape screen cannot
         * reproduce the "pinned to the bottom corner" bug.
         */
        private const val DEFAULT_REL_X = 0f
        private const val DEFAULT_REL_Y = 1000f / 1812f
        private const val DEFAULT_SIZE = 32
    }
}
