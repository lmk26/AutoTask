/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.ImageCriterion
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * Image criteria: check whether a template image exists on the current
 * screen, returning its coordinates when found.
 *
 * @author xjunz 2024/02/01
 */
class ImageCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    @AppletOrdinal(0x0000)
    val screenContainsImage = appletOption(R.string.screen_contains_image) {
        ImageCriterion()
    }.withValueArgument<String>(
        R.string.template_image, variantValueType = VariantArgType.TEXT_IMAGE
    ).withValueArgument<Int>(
        R.string.similarity, variantValueType = VariantArgType.INT_PERCENT
    ).withValueArgument<Int>(
        R.string.search_area_mode, variantValueType = VariantArgType.NONE
    ).withValueArgument<String>(
        R.string.search_area_region, variantValueType = VariantArgType.NONE
    ).withValueArgument<Int>(
        R.string.capture_delay, variantValueType = VariantArgType.INT_INTERVAL
    ).withValueArgument<Int>(
        R.string.capture_timeout, variantValueType = VariantArgType.INT_INTERVAL
    ).withResult<Rect>(
        R.string.image_found_position
    ).withResult<Int>(
        R.string.image_center_coordinate, VariantArgType.INT_COORDINATE
    ).withValuesDescriber { _, values ->
        val base64 = values[0] as? String
        val similarity = values[1] as? Int ?: 85
        if (base64.isNullOrEmpty()) {
            R.string.no_template_image.text
        } else {
            val size = runCatching {
                val bytes = Base64.decode(base64.trim(), Base64.DEFAULT)
                val opts = android.graphics.BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                "${opts.outWidth}x${opts.outHeight}"
            }.getOrNull()
            if (size == null) {
                R.string.template_image.text
            } else {
                R.string.format_template_image_summary.format(size, similarity)
            }
        }
    }
}