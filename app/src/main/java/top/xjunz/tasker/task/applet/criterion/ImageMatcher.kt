/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.criterion

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import top.xjunz.shared.trace.logcat

/**
 * Finds a template bitmap inside a screenshot using grayscale normalized
 * cross-correlation, mirroring the reference click-assistant's native
 * pipeline (cv::cvtColor RGBA->GRAY + cv::matchTemplate TM_CCOEFF_NORMED).
 *
 * Grayscale NCC is robust to brightness/contrast and works on low-texture
 * templates (e.g. dark title bars) where raw RGB matching fails: the
 * reference engine converts both images to gray before correlating, which
 * we replicate in pure Kotlin (the bundled libnative.so is a black box
 * whose RGBA/ARGB byte-order assumption mismatches Android Bitmaps and
 * scored ~45 even on a perfect match).
 *
 * @author xjunz 2024/02/01
 */
object ImageMatcher {

    /**
     * A located match with its confidence score.
     */
    internal class Hit(val rect: Rect, val score: Float)

    /**
     * Matching threshold (0..1). Larger values require a closer match.
     */
    const val DEFAULT_SIMILARITY_THRESHOLD = 0.7f

    /**
     * Sliding window stride for the coarse scan.
     */
    private const val COARSE_SCAN_STEP = 4

    /**
     * Coarse candidates within this score gap of the global best are all
     * kept, so the true target is never dropped when similar decoys outscore
     * it slightly.
     */
    private const val COARSE_KEEP_GAP = 0.05f

    /**
     * Max coarse candidates before truncating by score (descending).
     */
    private const val CANDIDATE_LIMIT = 300

    /**
     * Multi-scale template scales (relative to the template's native size).
     * Templates captured from a projection frame may differ slightly in
     * pixel density from the runtime screenshot; trying several scales finds
     * the target even when its on-screen size is a bit larger or smaller
     * (AutoJs6-style image pyramid, 5 levels).
     */
    private val SCALES = floatArrayOf(0.7f, 0.85f, 1.0f, 1.15f, 1.3f)

    /**
     * Weak threshold: scores at or above this but below the strict threshold
     * keep the search going across scales/regions instead of failing fast.
     * The strict (user) threshold remains the final accept bar, so a true
     * target slightly below it still gets a chance at another scale, while
     * decoys that merely clear weak never falsely match.
     */
    private const val WEAK_THRESHOLD = 0.7f

    /**
     * Slack between the coarse-scan max and the strict threshold below which
     * the fine scan is skipped entirely.
     *
     * Rationale (measured, see trace.log 2026-10-29): the fine scan re-scores
     * a +/-6px neighbourhood at step 2 and then takes a full-pixel
     * verification, and it never scored *higher* than the coarse max -- it
     * dropped by 0.005~0.015 (0.6207 -> 0.6128, 0.6260 -> 0.6122). So a
     * coarse max below `strict - 0.15` cannot reach `strict` in the fine pass
     * unless the fine pass invented +0.15 out of nowhere, which the data
     * shows it never does. The 0.15 margin is deliberately generous: at
     * strict=0.8 the shortcut only fires under 0.65, well below the 0.7 weak
     * bar that real-but-imperfect targets already clear.
     *
     * When the shortcut fires the returned score is the coarse max, so a
     * "near miss" is still reported as a miss with the same value the fine
     * pass would have found (within the measured tolerance).
     */
    private const val COARSE_SHORTCUT_GAP = 0.15f

    /**
     * Template gray-variance below this means the template is low-texture
     * (e.g. a dark title bar or flat UI block): NCC scores collapse there
     * (实测深灰标题菜单 var≈2700-3500 时 NCC 仅 ~0.56,而 MAD 稳定 0.90),
     * so the per-pixel MAD score is used instead. Raised from 40 to 5000 to
     * cover these flat UI elements.
     */
    private const val LOW_TEXTURE_VARIANCE = 5000f

    fun findTemplate(
        screenshot: Bitmap,
        template: Bitmap,
        threshold: Float = DEFAULT_SIMILARITY_THRESHOLD,
        searchArea: Rect? = null,
        deadlineElapsedRealtime: Long = Long.MAX_VALUE
    ): Rect? {
        // getPixel() requires CPU-accessible software bitmaps; screenshots
        // from UiAutomation may be Config#HARDWARE. Normalize first.
        val screen = screenshot.toSoftwareBitmap() ?: run {
            logcat("ImageMatcher: screenshot not usable (config=${screenshot.config})")
            return null
        }
        val rawTempl = template.toSoftwareBitmap() ?: run {
            logcat("ImageMatcher: template not usable (config=${template.config})")
            return null
        }
        val screenIsCopy = screen !== screenshot
        try {
            // Multi-scale search with dual threshold: a candidate at or above
            // the weak bar keeps searching other scales/regions, while only
            // a score at or above the strict (user) threshold is accepted.
            // This resolves "high threshold misses, low threshold mis-matches".
            val strict = threshold.coerceAtLeast(WEAK_THRESHOLD)
            var bestRect: Rect? = null
            var bestScore = -1f
            // Pass 1: search the configured region first, across all scales.
            // The target normally lives inside the region; resolving it here
            // avoids the very expensive full-screen scan below (2-3s per
            // scale on a 1080x2414 frame), which is what made manual-trigger
            // image matching feel slow (it used to fall back to the full
            // screen after every region miss, per scale).
            if (searchArea != null) {
                for (scale in SCALES) {
                    // Deadline check between scales: the region pass is the
                    // most expensive single step (~300ms), so a budget that
                    // already ran out must not start another scale.
                    if (SystemClock.elapsedRealtime() >= deadlineElapsedRealtime) {
                        logcat("ImageMatcher: deadline reached before scale=$scale (area)")
                        break
                    }
                    val templ = scaleTemplate(rawTempl, screen, scale) ?: continue
                    val templIsCopy = templ !== rawTempl
                    try {
                        val r = matchInArea(
                            screen, templ, strict, WEAK_THRESHOLD, searchArea, "area", deadlineElapsedRealtime
                        )
                        if (r != null) {
                            val s = r.score
                            if (s > bestScore) {
                                bestScore = s
                                bestRect = r.rect
                            }
                            if (bestScore >= strict) {
                                logcat("ImageMatcher: multi-scale hit score=$bestScore strict=$strict")
                                return bestRect
                            }
                        }
                    } finally {
                        if (templIsCopy) templ.recycle()
                    }
                }
            }
            // Pass 2: only when the region did not contain the target, search
            // the full screen across all scales. Downsample large frames 2x
            // first: the coarse scan cost grows with the frame area, and a
            // full 1080x2414 scan used to take 2-4s per scale. On a
            // half-resolution frame the scan is ~4x faster; the hit rect is
            // scaled back afterwards (position stays within ~2px on 2x).
            val fullScale = if (screen.width >= 800 && screen.height >= 800) 2 else 1
            if (fullScale > 1) {
                val dsScreen = android.graphics.Bitmap.createScaledBitmap(
                    screen, screen.width / fullScale, screen.height / fullScale, true
                )
                val dsTemplBase = android.graphics.Bitmap.createScaledBitmap(
                    rawTempl, rawTempl.width / fullScale, rawTempl.height / fullScale, true
                )
                try {
                    for (scale in SCALES) {
                        if (SystemClock.elapsedRealtime() >= deadlineElapsedRealtime) {
                            logcat("ImageMatcher: deadline reached before scale=$scale (full)")
                            break
                        }
                        val templ = scaleTemplate(dsTemplBase, dsScreen, scale) ?: continue
                        val templIsCopy = templ !== dsTemplBase
                        try {
                            val r = matchInArea(
                                dsScreen, templ, strict, WEAK_THRESHOLD, null, "full", deadlineElapsedRealtime
                            )
                            if (r != null) {
                                val rect = android.graphics.Rect(
                                    r.rect.left * fullScale, r.rect.top * fullScale,
                                    r.rect.right * fullScale, r.rect.bottom * fullScale
                                )
                                val s = r.score
                                if (s > bestScore) {
                                    bestScore = s
                                    bestRect = rect
                                }
                                if (bestScore >= strict) {
                                    logcat("ImageMatcher: multi-scale hit score=$bestScore strict=$strict")
                                    return rect
                                }
                            }
                        } finally {
                            if (templIsCopy) templ.recycle()
                        }
                    }
                } finally {
                    dsScreen.recycle()
                    dsTemplBase.recycle()
                }
            } else {
                for (scale in SCALES) {
                    if (SystemClock.elapsedRealtime() >= deadlineElapsedRealtime) {
                        logcat("ImageMatcher: deadline reached before scale=$scale (full)")
                        break
                    }
                    val templ = scaleTemplate(rawTempl, screen, scale) ?: continue
                    val templIsCopy = templ !== rawTempl
                    try {
                        val r = matchInArea(
                            screen, templ, strict, WEAK_THRESHOLD, null, "full", deadlineElapsedRealtime
                        )
                        if (r != null) {
                            val s = r.score
                            if (s > bestScore) {
                                bestScore = s
                                bestRect = r.rect
                            }
                            if (bestScore >= strict) {
                                logcat("ImageMatcher: multi-scale hit score=$bestScore strict=$strict")
                                return bestRect
                            }
                        }
                    } finally {
                        if (templIsCopy) templ.recycle()
                    }
                }
            }
            if (bestRect != null && bestScore >= strict) {
                logcat("ImageMatcher: multi-scale hit score=$bestScore strict=$strict")
                return bestRect
            }
            logcat(
                "ImageMatcher: multi-scale no match best=$bestScore " +
                    "weak=$WEAK_THRESHOLD strict=$strict"
            )
            return null
        } finally {
            if (screenIsCopy) screen.recycle()
        }
    }

    /**
     * Scales the template to the given relative scale; returns the original
     * when the scale is ~1 or scaling would exceed the screen.
     */
    private fun scaleTemplate(
        templ: Bitmap,
        screen: Bitmap,
        scale: Float
    ): Bitmap? {
        if (kotlin.math.abs(scale - 1f) < 0.01f) return templ
        val w = (templ.width * scale).toInt().coerceIn(1, screen.width - 1)
        val h = (templ.height * scale).toInt().coerceIn(1, screen.height - 1)
        return runCatching {
            android.graphics.Bitmap.createScaledBitmap(templ, w, h, true)
        }.onFailure {
            logcat("ImageMatcher: scale failed - ${it.message}")
        }.getOrNull()
    }

    private fun matchInArea(
        screen: Bitmap,
        templ: Bitmap,
        strict: Float,
        weak: Float,
        searchArea: Rect?,
        tag: String,
        deadlineElapsedRealtime: Long = Long.MAX_VALUE
    ): Hit? {
        val start = System.currentTimeMillis()
        logcat(
            "ImageMatcher[$tag]: screen=${screen.width}x${screen.height} " +
                "template=${templ.width}x${templ.height} strict=$strict weak=$weak searchArea=$searchArea"
        )
        if (screen.width < templ.width || screen.height < templ.height) {
            logcat("ImageMatcher[$tag]: template larger than screen, skip")
            return null
        }
        val screenW = screen.width
        val screenH = screen.height
        val tempW = templ.width
        val tempH = templ.height
        val searchLeft = searchArea?.left?.coerceIn(0, screenW - tempW) ?: 0
        val searchTop = searchArea?.top?.coerceIn(0, screenH - tempH) ?: 0
        val searchRight = (searchArea?.right ?: screenW).coerceAtMost(screenW)
        val searchBottom = (searchArea?.bottom ?: screenH).coerceAtMost(screenH)
        val maxX = (searchRight - tempW).coerceAtLeast(searchLeft)
        val maxY = (searchBottom - tempH).coerceAtLeast(searchTop)

        // Read pixels once into flat arrays; per-pixel getPixel() on a
        // 1080x2414 screenshot would cost hundreds of millions of native
        // calls and hang the task for minutes.
        val screenPx = IntArray(screenW * screenH)
        screen.getPixels(screenPx, 0, screenW, 0, 0, screenW, screenH)
        val tempPx = IntArray(tempW * tempH)
        templ.getPixels(tempPx, 0, tempW, 0, 0, tempW, tempH)

        // Choose the score metric: low-texture templates (e.g. dark title
        // bars) have tiny gray variance where NCC is numerically unstable;
        // use the per-pixel MAD score there instead.
        var sumT = 0f
        var sumTT = 0f
        for (i in tempPx.indices) {
            val v = luminance(tempPx[i])
            sumT += v
            sumTT += v * v
        }
        val nT = tempPx.size
        val varT = (sumTT / nT - (sumT / nT) * (sumT / nT)).coerceAtLeast(0f)
        val useMad = varT < LOW_TEXTURE_VARIANCE
        logcat("ImageMatcher[$tag]: template var=$varT metric=${if (useMad) "MAD" else "NCC"}")

        // Coarse scan: score every window in the area, find the global max,
        // then collect every window within COARSE_KEEP_GAP of it. This never
        // drops the true target (an earlier FIFO buffer did).
        var coarseMax = -1f
        var y = searchTop
        while (y <= maxY) {
            var x = searchLeft
            while (x <= maxX) {
                val s = scoreAt(
                    screenPx, screenW, tempPx, tempW, tempH, x, y, COARSE_SCAN_STEP, useMad
                )
                if (s > coarseMax) coarseMax = s
                x += COARSE_SCAN_STEP
            }
            if (SystemClock.elapsedRealtime() >= deadlineElapsedRealtime) {
                logcat("ImageMatcher[$tag]: deadline reached during coarse scan")
                // No verified position yet; fall through to the shortcut /
                // fine pass, which will short-circuit on the same deadline.
                break
            }
            y += COARSE_SCAN_STEP
        }
        val coarseBest = ArrayList<IntArray>()
        val coarseScores = ArrayList<Float>()
        y = searchTop
        while (y <= maxY) {
            var x = searchLeft
            while (x <= maxX) {
                val score = scoreAt(
                    screenPx, screenW, tempPx, tempW, tempH, x, y, COARSE_SCAN_STEP, useMad
                )
                if (score >= coarseMax - COARSE_KEEP_GAP) {
                    coarseScores.add(score)
                    coarseBest.add(intArrayOf(x, y))
                }
                x += COARSE_SCAN_STEP
            }
            y += COARSE_SCAN_STEP
        }
        // Truncate by score (descending) if too many windows tied.
        if (coarseBest.size > CANDIDATE_LIMIT) {
            val order = coarseScores.indices.sortedByDescending { coarseScores[it] }
            val keep = order.take(CANDIDATE_LIMIT).toIntArray()
            val newBest = ArrayList<IntArray>(CANDIDATE_LIMIT)
            val newScores = ArrayList<Float>(CANDIDATE_LIMIT)
            for (i in keep) {
                newBest.add(coarseBest[i])
                newScores.add(coarseScores[i])
            }
            coarseBest.clear()
            coarseScores.clear()
            coarseBest.addAll(newBest)
            coarseScores.addAll(newScores)
        }
        logcat(
            "ImageMatcher[$tag]: coarse max=$coarseMax candidates=${coarseBest.size} " +
                "elapsed=${System.currentTimeMillis() - start}ms"
        )

        // Shortcut: the fine scan never scored above the coarse max (measured
        // drop 0.005~0.015), so a coarse max that is still COARSE_SHORTCUT_GAP
        // short of the strict bar cannot produce a hit. Skip the fine pass and
        // report the near miss, saving the ~300 candidate verifications that
        // dominated the "not found" latency (341ms -> 21ms of scanning).
        // Screen/template lifetime is owned by the caller, so nothing is
        // recycled here.
        if (coarseMax < strict - COARSE_SHORTCUT_GAP) {
            logcat(
                "ImageMatcher[$tag]: coarse shortcut, skip fine scan " +
                    "coarseMax=$coarseMax cutoff=${strict - COARSE_SHORTCUT_GAP} " +
                    "elapsed=${System.currentTimeMillis() - start}ms"
            )
            return null
        }

        // Fine scan: re-check the neighborhood of every coarse candidate.
        var bestScore = -1f
        var bestX = 0
        var bestY = 0
        val fineRadius = COARSE_SCAN_STEP + 2
        if (SystemClock.elapsedRealtime() >= deadlineElapsedRealtime) {
            logcat("ImageMatcher[$tag]: deadline reached, skip fine scan")
            return null
        }
        for (i in 0 until coarseBest.size) {
            val candidate = coarseBest[i]
            val cx = candidate[0]
            val cy = candidate[1]
            var fy = (cy - fineRadius).coerceAtLeast(searchTop)
            while (fy <= maxY && fy <= cy + fineRadius) {
                var fx = (cx - fineRadius).coerceAtLeast(searchLeft)
                while (fx <= maxX && fx <= cx + fineRadius) {
                    val score = scoreAt(
                        screenPx, screenW, tempPx, tempW, tempH, fx, fy, 2, useMad
                    )
                    if (score > bestScore) {
                        bestScore = score
                        bestX = fx
                        bestY = fy
                    }
                    fx += 2
                }
                fy += 2
            }
        }
        // Final verification: re-score the best position with every pixel
        // (no sampling) so a lucky sparse sample cannot cause a false match.
        val finalScore = scoreAt(
            screenPx, screenW, tempPx, tempW, tempH, bestX, bestY, 1, useMad
        )
        if (finalScore >= strict) {
            logcat(
                "ImageMatcher[$tag]: found at ($bestX,$bestY) score=$finalScore " +
                    "elapsed=${System.currentTimeMillis() - start}ms"
            )
            return Hit(Rect(bestX, bestY, bestX + tempW, bestY + tempH), finalScore)
        }
        logcat(
            "ImageMatcher[$tag]: not found bestScore=$finalScore " +
                "elapsed=${System.currentTimeMillis() - start}ms"
        )
        return null
    }

    /**
     * Dispatches to NCC or the MAD score depending on template texture.
     */
    private fun scoreAt(
        screenPx: IntArray,
        screenW: Int,
        tempPx: IntArray,
        tempW: Int,
        tempH: Int,
        offsetX: Int,
        offsetY: Int,
        step: Int,
        useMad: Boolean
    ): Float {
        return if (useMad) {
            similarityMad(screenPx, screenW, tempPx, tempW, tempH, offsetX, offsetY, step)
        } else {
            similarityNcc(screenPx, screenW, tempPx, tempW, tempH, offsetX, offsetY, step)
        }
    }

    /**
     * Per-pixel mean absolute difference score: 1 - MAD/128. Continuous and
     * stable for low-texture templates where NCC variance collapses.
     */
    private fun similarityMad(
        screenPx: IntArray,
        screenW: Int,
        tempPx: IntArray,
        tempW: Int,
        tempH: Int,
        offsetX: Int,
        offsetY: Int,
        step: Int
    ): Float {
        var sum = 0f
        var n = 0
        var ty = 0
        while (ty < tempH) {
            var tx = 0
            while (tx < tempW) {
                val sp = screenPx[(offsetY + ty) * screenW + offsetX + tx]
                val tp = tempPx[ty * tempW + tx]
                val ar = sp shr 16 and 0xFF
                val ag = sp shr 8 and 0xFF
                val ab = sp and 0xFF
                val br = tp shr 16 and 0xFF
                val bg = tp shr 8 and 0xFF
                val bb = tp and 0xFF
                sum += kotlin.math.abs(ar - br)
                sum += kotlin.math.abs(ag - bg)
                sum += kotlin.math.abs(ab - bb)
                n += 3
                tx += step
            }
            ty += step
        }
        if (n == 0) return 0f
        return (1f - sum / n / 128f).coerceIn(0f, 1f)
    }

    /**
     * Grayscale intensity of an ARGB pixel (0..255).
     */
    private fun luminance(p: Int): Float {
        val r = p shr 16 and 0xFF
        val g = p shr 8 and 0xFF
        val b = p and 0xFF
        return r * 0.299f + g * 0.587f + b * 0.114f
    }

    /**
     * Zero-mean normalized cross-correlation (OpenCV TM_CCOEFF_NORMED) on
     * grayscale. Robust to brightness/contrast; works on low-texture
     * templates. Returns ~1 for a structurally identical region.
     */
    private fun similarityNcc(
        screenPx: IntArray,
        screenW: Int,
        tempPx: IntArray,
        tempW: Int,
        tempH: Int,
        offsetX: Int,
        offsetY: Int,
        step: Int
    ): Float {
        var n = 0
        var sumT = 0f
        var sumS = 0f
        var sumTT = 0f
        var sumSS = 0f
        var sumTS = 0f
        var ty = 0
        while (ty < tempH) {
            var tx = 0
            while (tx < tempW) {
                val t = luminance(tempPx[ty * tempW + tx])
                val s = luminance(screenPx[(offsetY + ty) * screenW + offsetX + tx])
                sumT += t
                sumS += s
                sumTT += t * t
                sumSS += s * s
                sumTS += t * s
                n++
                tx += step
            }
            ty += step
        }
        if (n == 0) return 0f
        val meanT = sumT / n
        val meanS = sumS / n
        val cov = sumTS / n - meanT * meanS
        val varT = (sumTT / n - meanT * meanT).coerceAtLeast(0f)
        val varS = (sumSS / n - meanS * meanS).coerceAtLeast(0f)
        if (varT <= 1e-4f || varS <= 1e-4f) return 0f
        return cov / kotlin.math.sqrt(varT * varS)
    }

    /**
     * Returns a CPU-accessible software bitmap: reuses the input when it is
     * already ARGB_8888, otherwise copies it (HARDWARE -> software). Returns
     * null if the bitmap is not usable.
     */
    private fun Bitmap.toSoftwareBitmap(): Bitmap? {
        if (config == Bitmap.Config.ARGB_8888 && !isRecycled) return this
        return runCatching {
            if (isRecycled) {
                logcat("ImageMatcher: bitmap already recycled")
                null
            } else {
                copy(Bitmap.Config.ARGB_8888, false)
            }
        }.onFailure {
            logcat("ImageMatcher: bitmap copy failed - ${it.message}")
        }.getOrNull()
    }
}
