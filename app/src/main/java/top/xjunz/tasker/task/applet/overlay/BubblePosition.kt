/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.overlay

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Screen-size and relative-position math shared by the manual-trigger bubble overlay and its
 * manager, so the two cannot disagree about which edge `x` counts from or how the ratio is
 * clamped.
 *
 * The overlay window is declared with `Gravity.TOP or Gravity.END`, which means a window `x`
 * is the distance from the **right** edge, not the left one. Every ratio here carries the same
 * meaning: `0` = right/top edge, `1` = the far (left/bottom) edge.
 *
 * Ratios are computed against the *available drag range* (`screen - bubble`) rather than the
 * raw screen size, so a stored ratio maps back to the same visual spot on a rotated or
 * resized screen instead of overflowing an edge.
 *
 * @author xjunz 2024/12/04
 */
object BubblePosition {

    /** Screen size plus the bubble's own footprint, i.e. everything needed to clamp a window. */
    data class Metrics(val screenW: Int, val screenH: Int, val sizePx: Int) {

        /** Largest usable `x` for `Gravity.END` (distance from the right edge). */
        val maxX: Int get() = (screenW - sizePx).coerceAtLeast(0)

        /** Largest usable `y` (distance from the top edge). */
        val maxY: Int get() = (screenH - sizePx).coerceAtLeast(0)
    }

    /**
     * Real screen bounds for the overlay window's coordinate space.
     *
     * API 30+ asks the WindowManager for the current window metrics; older releases (and any
     * window that reports a degenerate size) fall back to the display, then to the app's
     * display metrics. The final fallback keeps this working on Android 7.1, where
     * `displayMetrics` is the only source every code path can rely on.
     */
    fun screenBounds(context: Context): Point {
        val wm = runCatching { context.getSystemService(WindowManager::class.java) }.getOrNull()
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = runCatching { wm.currentWindowMetrics.bounds }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return Point(bounds.width(), bounds.height())
                }
            }
            val real = Point()
            try {
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(real)
            } catch (_: Throwable) {}
            if (real.x > 0 && real.y > 0) return real
        }
        val dm = context.resources.displayMetrics
        return Point(dm.widthPixels, dm.heightPixels)
    }

    fun metrics(context: Context, sizePx: Int): Metrics {
        val bounds = screenBounds(context)
        return Metrics(bounds.x, bounds.y, sizePx)
    }

    /** Pixel offset to ratio in `0..1`. A degenerate range collapses to 0 instead of NaN. */
    fun toRatio(px: Int, max: Int): Float {
        if (max <= 0) return 0f
        return (px.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    /** Ratio back to a pixel offset, clamped into the legal range. */
    fun toPx(ratio: Float, max: Int): Int {
        if (max <= 0) return 0
        if (!ratio.isFinite()) return 0
        return (ratio.coerceIn(0f, 1f) * max.toFloat()).roundToInt().coerceIn(0, max)
    }

    fun clampPx(px: Int, max: Int): Int = px.coerceIn(0, max.coerceAtLeast(0))
}
