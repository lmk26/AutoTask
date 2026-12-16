/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.widget

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * A RecyclerView that stays as compact as its content when the item count
 * is small, and caps its height (scrolling internally) when the content
 * would exceed [maxHeight]. A plain RecyclerView inside a ConstraintLayout
 * with constrainedHeight is measured with an EXACTLY spec sized to the full
 * remaining space, so a short parameter list stretches and leaves a large
 * blank area below it; this view measures its items instead.
 */
class AutoHeightRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    /**
     * Cap on the measured height; longer content scrolls inside the view.
     */
    var maxHeight: Int = (400 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val hMode = MeasureSpec.getMode(heightSpec)
        val hSize = MeasureSpec.getSize(heightSpec)
        if (hMode == MeasureSpec.EXACTLY) {
            // ConstraintLayout (constrainedHeight) hands us the full
            // remaining space; measure the items instead so a short list
            // stays compact, then cap so a long list scrolls.
            super.onMeasure(
                widthSpec,
                MeasureSpec.makeMeasureSpec(Int.MAX_VALUE shr 2, MeasureSpec.AT_MOST)
            )
            val contentHeight = measuredHeight
            val cap = minOf(maxHeight, hSize)
            if (contentHeight > cap) {
                setMeasuredDimension(measuredWidth, cap)
            }
        } else {
            super.onMeasure(widthSpec, heightSpec)
            if (measuredHeight > maxHeight) {
                setMeasuredDimension(measuredWidth, maxHeight)
            }
        }
    }
}
