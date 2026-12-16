/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.delay
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.task.applet.flow.ref.ImageReferent

/**
 * Checks whether a given template image exists on the current screen.
 *
 * It follows the same execution model as every other criterion in the app:
 * it is a [Criterion] whose match value is the template image (base64 PNG in
 * the first value argument) and whose target is [Unit] (there is no external
 * UiObjectTarget). On success the matched coordinates are returned through
 * [AppletResult.returned], so subsequent rules can refer to them. Its
 * relation ("and"/"or") is freely toggled from the UI like any other rule.
 *
 * @author xjunz 2024/02/01
 */
class ImageCriterion : Criterion<Unit, String>() {

    override suspend fun matchTarget(target: Unit, value: String): AppletResult {
        fun trace(msg: String) {
            logcat(msg)
            top.xjunz.tasker.task.runtime.PrivilegedTraceLog.log(msg)
        }
        // Per-attempt delay before capture (lets the UI settle after a
        // transition) and total timeout. Within the timeout the criterion
        // keeps capturing & matching until a hit or the deadline.
        val delayMs = values[4]?.casted<Int>() ?: 100
        val timeoutMs = values[5]?.casted<Int>() ?: 3000
        trace("ImageCriterion: matchTarget called, delay=${delayMs}ms timeout=${timeoutMs}ms template=${value.take(16)}...")
        val template = decodeTemplate(value)
        if (template == null) {
            trace("ImageCriterion: template decode failed")
            return AppletResult.failed("模板图片无效")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            template.recycle()
            trace("ImageCriterion: requires API 30+")
            return AppletResult.failed("此规则需要 Android 11+")
        }
        // Similarity is the second value argument (percentage 0..100).
        val similarity = values[1]?.casted<Int>()?.toFloat()?.div(100f)
            ?: ImageMatcher.DEFAULT_SIMILARITY_THRESHOLD
        // Search scope: values[2] is 0 (full screen) or 1 (the captured
        // region only); values[3] carries "left,top,right,bottom".
        val searchArea = if ((values[2]?.casted<Int>() ?: 0) == 1) {
            (values[3] as? String)?.split(",")?.mapNotNull { it.trim().toIntOrNull() }
                ?.takeIf { it.size == 4 }
                ?.let { Rect(it[0], it[1], it[2], it[3]) }
        } else {
            null
        }
        // Budgeted retry loop: every capture+match shares one explicit
        // deadline, so a single attempt can never blow past [timeoutMs]
        // (a 5s timeout used to take 14.1s because the deadline was only
        // checked between attempts). Aborting mid-attempt yields a negative
        // result, so callers must not treat an aborted attempt as a verified
        // miss.
        val start = SystemClock.elapsedRealtime()
        var attempt = 0
        try {
            while (true) {
                attempt++
                val now = SystemClock.elapsedRealtime()
                val remaining = timeoutMs - (now - start)
                if (remaining <= 0) {
                    trace("ImageCriterion: timeout reached before attempt $attempt")
                    break
                }
                // delay() instead of Thread.sleep(): matchTarget is a suspend
                // fun, so waiting must not pin a Dispatchers.Default worker.
                if (delayMs > 0) delay(delayMs.toLong().coerceAtMost(remaining))
                val captureDeadline = start + timeoutMs
                val capture = ScreenCaptureUtil.captureFullScreen()
                val screen = capture.bitmap
                if (screen == null) {
                    trace("ImageCriterion: attempt $attempt no screen - ${capture.error}")
                    if (SystemClock.elapsedRealtime() >= captureDeadline) break
                    continue
                }
                // Skip matching on a uniform (black/transition) frame.
                val variance = screen.grayVariance()
                var rect: Rect? = null
                if (variance >= MIN_SCREEN_VARIANCE) {
                    rect = ImageMatcher.findTemplate(
                        screen, template, similarity, searchArea,
                        deadlineElapsedRealtime = captureDeadline
                    )
                } else {
                    trace("ImageCriterion: attempt $attempt screen not ready (variance $variance)")
                }
                screen.recycle()
                if (rect != null) {
                    trace("ImageCriterion: matched at $rect (attempt $attempt)")
                    return ImageReferent(Rect(rect)).asResult()
                }
                if (SystemClock.elapsedRealtime() >= captureDeadline) {
                    trace("ImageCriterion: not found after $attempt attempt(s), timeout ${timeoutMs}ms")
                    break
                }
            }
        } finally {
            template.recycle()
        }
        return AppletResult.EMPTY_FAILURE
    }

    private fun decodeTemplate(base64: String): Bitmap? {
        return runCatching {
            val bytes = Base64.decode(base64.trim(), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    fun setTemplate(bitmap: Bitmap) {
        val bytes = java.io.ByteArrayOutputStream().also {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        values = mapOf(0 to Base64.encodeToString(bytes, Base64.DEFAULT))
    }
}

/**
 * Minimum gray variance for a screenshot to be considered a real UI frame
 * rather than a black/blank transition frame. Screenshots of an actual app
 * easily exceed this; a mid-animation black frame sits near zero.
 */
private const val MIN_SCREEN_VARIANCE = 30f

/**
 * Gray-level variance of the bitmap, sampled coarsely for speed. Near-zero
 * for a uniform (black/blank) frame, large for a real UI. Screenshots may
 * be HARDWARE config, so normalize to a software bitmap first (getPixel on
 * HARDWARE throws).
 */
private fun Bitmap.grayVariance(): Float {
    if (width <= 0 || height <= 0) return 0f
    val soft = if (config == Bitmap.Config.ARGB_8888 && !isRecycled) {
        this
    } else {
        runCatching { copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return 0f
    }
    val step = 4
    var sum = 0f
    var sum2 = 0f
    var n = 0
    var y = 0
    while (y < soft.height) {
        var x = 0
        while (x < soft.width) {
            val p = soft.getPixel(x, y)
            val v = (p shr 16 and 0xFF) * 0.299f + (p shr 8 and 0xFF) * 0.587f + (p and 0xFF) * 0.114f
            sum += v
            sum2 += v * v
            n++
            x += step
        }
        y += step
    }
    if (soft !== this) soft.recycle()
    if (n == 0) return 0f
    val mean = sum / n
    return (sum2 / n - mean * mean).coerceAtLeast(0f)
}
