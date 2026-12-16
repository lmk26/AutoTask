/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * A draggable, resizable rectangle selection overlay drawn on top of the
 * real screen. The four corners can be dragged to resize; dragging inside
 * the rectangle moves it. The selection is in view coordinates.
 *
 * @author xjunz 2024/02/01
 */
class RectSelectionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val selectionPaint = Paint().apply {
        color = Color.CYAN
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val cornerPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val activeCornerPaint = Paint().apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val dimPaint = Paint().apply {
        color = Color.argb(100, 0, 0, 0)
    }

    /**
     * Minimum size of the selection in px.
     */
    private val minSize = 8.dp

    /**
     * Step used by the directional arrow nudge.
     */
    private val nudgeStep = 8.dp

    /**
     * Touch slop for corner handles.
     */
    private val cornerTouchRadius = 32.dp

    private var downX = 0f
    private var downY = 0f

    /**
     * Which mode is the current gesture in.
     */
    private var dragMode = DragMode.NONE

    /**
     * The last drag mode performed by the user; used by the arrow keys to
     * decide whether to nudge that corner or move the whole box.
     */
    var activeDragMode: Int = 0
        private set

    var selectionRect = RectF()

    var onSelectionChanged: ((RectF) -> Unit)? = null

    init {
        // Initial selection: centered, about one third of the screen.
        addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            if (selectionRect.width() <= 0f && selectionRect.height() <= 0f) {
                val w = (r - l).toFloat()
                val h = (b - t).toFloat()
                val sw = w / 3
                val sh = h / 3
                selectionRect.set(
                    w / 2 - sw / 2, h / 2 - sh / 2,
                    w / 2 + sw / 2, h / 2 + sh / 2
                )
                onSelectionChanged?.invoke(selectionRect)
                invalidate()
            }
        }
    }

    private enum class DragMode(val id: Int) {
        NONE(0), MOVE(1),
        RESIZE_TOP_LEFT(2), RESIZE_TOP_RIGHT(3),
        RESIZE_BOTTOM_LEFT(4), RESIZE_BOTTOM_RIGHT(5)
    }

    private fun hitTest(x: Float, y: Float): DragMode {
        val rect = selectionRect
        if (near(x, rect.left) && near(y, rect.top)) return DragMode.RESIZE_TOP_LEFT
        if (near(x, rect.right) && near(y, rect.top)) return DragMode.RESIZE_TOP_RIGHT
        if (near(x, rect.left) && near(y, rect.bottom)) return DragMode.RESIZE_BOTTOM_LEFT
        if (near(x, rect.right) && near(y, rect.bottom)) return DragMode.RESIZE_BOTTOM_RIGHT
        if (rect.contains(x, y)) return DragMode.MOVE
        return DragMode.NONE
    }

    private fun near(a: Float, b: Float): Boolean {
        return kotlin.math.abs(a - b) <= cornerTouchRadius
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragMode = hitTest(event.x, event.y)
                if (dragMode != DragMode.NONE) {
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragMode == DragMode.NONE) return false
                val dx = event.x - downX
                val dy = event.y - downY
                when (dragMode) {
                    DragMode.MOVE -> {
                        selectionRect.offset(dx, dy)
                        clampToView()
                    }

                    DragMode.RESIZE_TOP_LEFT -> {
                        selectionRect.left += dx
                        selectionRect.top += dy
                    }

                    DragMode.RESIZE_TOP_RIGHT -> {
                        selectionRect.right += dx
                        selectionRect.top += dy
                    }

                    DragMode.RESIZE_BOTTOM_LEFT -> {
                        selectionRect.left += dx
                        selectionRect.bottom += dy
                    }

                    DragMode.RESIZE_BOTTOM_RIGHT -> {
                        selectionRect.right += dx
                        selectionRect.bottom += dy
                    }

                    DragMode.NONE -> {}
                }
                enforceMinSize()
                downX = event.x
                downY = event.y
                onSelectionChanged?.invoke(selectionRect)
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragMode != DragMode.NONE) {
                    activeDragMode = dragMode.id
                }
                dragMode = DragMode.NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun clampToView() {
        val w = width.toFloat()
        val h = height.toFloat()
        selectionRect.left = selectionRect.left.coerceIn(0f, w - minSize)
        selectionRect.top = selectionRect.top.coerceIn(0f, h - minSize)
        selectionRect.right = selectionRect.right.coerceIn(minSize, w)
        selectionRect.bottom = selectionRect.bottom.coerceIn(minSize, h)
    }

    private fun enforceMinSize() {
        if (selectionRect.width() < minSize) {
            selectionRect.right = selectionRect.left + minSize
        }
        if (selectionRect.height() < minSize) {
            selectionRect.bottom = selectionRect.top + minSize
        }
        clampToView()
    }

    /**
     * Directional nudge. If the user's last gesture was a corner resize,
     * the arrows move that corner (extend/shrink the box); otherwise the
     * arrows move the whole box.
     */
    fun nudge(left: Boolean = false, right: Boolean = false, up: Boolean = false, down: Boolean = false): Boolean {
        val before = RectF(selectionRect)
        when (activeDragMode) {
            DragMode.RESIZE_TOP_LEFT.id -> {
                if (left) selectionRect.left = (selectionRect.left - nudgeStep).coerceAtLeast(0f)
                if (right) selectionRect.left = (selectionRect.left + nudgeStep).coerceAtMost(selectionRect.right - minSize)
                if (up) selectionRect.top = (selectionRect.top - nudgeStep).coerceAtLeast(0f)
                if (down) selectionRect.top = (selectionRect.top + nudgeStep).coerceAtMost(selectionRect.bottom - minSize)
            }

            DragMode.RESIZE_TOP_RIGHT.id -> {
                if (left) selectionRect.right = (selectionRect.right - nudgeStep).coerceAtLeast(selectionRect.left + minSize)
                if (right) selectionRect.right = (selectionRect.right + nudgeStep).coerceAtMost(width.toFloat())
                if (up) selectionRect.top = (selectionRect.top - nudgeStep).coerceAtLeast(0f)
                if (down) selectionRect.top = (selectionRect.top + nudgeStep).coerceAtMost(selectionRect.bottom - minSize)
            }

            DragMode.RESIZE_BOTTOM_LEFT.id -> {
                if (left) selectionRect.left = (selectionRect.left - nudgeStep).coerceAtLeast(0f)
                if (right) selectionRect.left = (selectionRect.left + nudgeStep).coerceAtMost(selectionRect.right - minSize)
                if (up) selectionRect.bottom = (selectionRect.bottom - nudgeStep).coerceAtLeast(selectionRect.top + minSize)
                if (down) selectionRect.bottom = (selectionRect.bottom + nudgeStep).coerceAtMost(height.toFloat())
            }

            DragMode.RESIZE_BOTTOM_RIGHT.id -> {
                if (left) selectionRect.right = (selectionRect.right - nudgeStep).coerceAtLeast(selectionRect.left + minSize)
                if (right) selectionRect.right = (selectionRect.right + nudgeStep).coerceAtMost(width.toFloat())
                if (up) selectionRect.bottom = (selectionRect.bottom - nudgeStep).coerceAtLeast(selectionRect.top + minSize)
                if (down) selectionRect.bottom = (selectionRect.bottom + nudgeStep).coerceAtMost(height.toFloat())
            }

            else -> {
                // Move the whole box.
                var nx = 0f
                var ny = 0f
                if (left) nx -= nudgeStep
                if (right) nx += nudgeStep
                if (up) ny -= nudgeStep
                if (down) ny += nudgeStep
                selectionRect.offset(nx, ny)
                clampToView()
            }
        }
        val changed = selectionRect != before
        if (changed) {
            onSelectionChanged?.invoke(selectionRect)
            invalidate()
        }
        return changed
    }

    fun toBitmapRect(
        sourceWidth: Int,
        sourceHeight: Int,
        scale: Float,
        viewWidth: Int,
        viewHeight: Int,
        offsetX: Int = 0,
        offsetY: Int = 0
    ): android.graphics.Rect? {
        if (selectionRect.width() < 4 || selectionRect.height() < 4) {
            return null
        }
        // Inverse of the overlay's display: the screenshot is shown with
        // fitCenter (scale = min(view/src)), centered with letterbox on the
        // axis with spare room. A view pixel maps to the bitmap as
        // (viewCoord - letterbox) / scale, plus the window's screen offset
        // (zero here: the overlay spans the full screen).
        val displayW = sourceWidth * scale
        val displayH = sourceHeight * scale
        val letterX = (viewWidth - displayW) / 2f
        val letterY = (viewHeight - displayH) / 2f
        val l = ((selectionRect.left - letterX) / scale + offsetX).toInt().coerceIn(0, sourceWidth)
        val t = ((selectionRect.top - letterY) / scale + offsetY).toInt().coerceIn(0, sourceHeight)
        val r = ((selectionRect.right - letterX) / scale + offsetX).toInt().coerceIn(0, sourceWidth)
        val b = ((selectionRect.bottom - letterY) / scale + offsetY).toInt().coerceIn(0, sourceHeight)
        return if (r > l && b > t) android.graphics.Rect(l, t, r, b) else null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (selectionRect.width() > 0 && selectionRect.height() > 0) {
            // Dim the area outside the selection.
            canvas.save()
            canvas.drawRect(0f, 0f, width.toFloat(), selectionRect.top, dimPaint)
            canvas.drawRect(0f, selectionRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
            canvas.drawRect(0f, selectionRect.top, selectionRect.left, selectionRect.bottom, dimPaint)
            canvas.drawRect(
                selectionRect.right, selectionRect.top, width.toFloat(), selectionRect.bottom, dimPaint
            )
            canvas.restore()
            canvas.drawRect(selectionRect, selectionPaint)
            // Corner handles: half the previous size; the selected corner
            // (from the last gesture) is highlighted in green. When the
            // user moves the box (MOVE / none), all corners use the
            // default color.
            val h = 7.dp
            val active = activeDragMode
            drawCorner(canvas, selectionRect.left, selectionRect.top, h,
                if (active == DragMode.RESIZE_TOP_LEFT.id) activeCornerPaint else cornerPaint)
            drawCorner(canvas, selectionRect.right, selectionRect.top, h,
                if (active == DragMode.RESIZE_TOP_RIGHT.id) activeCornerPaint else cornerPaint)
            drawCorner(canvas, selectionRect.left, selectionRect.bottom, h,
                if (active == DragMode.RESIZE_BOTTOM_LEFT.id) activeCornerPaint else cornerPaint)
            drawCorner(canvas, selectionRect.right, selectionRect.bottom, h,
                if (active == DragMode.RESIZE_BOTTOM_RIGHT.id) activeCornerPaint else cornerPaint)
        }
    }

    private fun drawCorner(canvas: Canvas, x: Float, y: Float, h: Float, paint: Paint) {
        canvas.drawRect(x - h, y - h, x + h, y + h, paint)
    }

    private val Int.dp: Float
        get() = this * resources.displayMetrics.density
}