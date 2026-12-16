/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.value

import top.xjunz.tasker.engine.applet.base.Applet

/**
 * @author xjunz 2023/01/13
 */
object VariantArgType {

    /**
     * A bit mask indicating that a variant type is not responsible for type matching.
     */
    private const val MASK_IGNORE_VARIANT_TYPE_WHEN_MATCHING = 1 shl 24

    const val NONE = -1

    const val BITS_SWIPE = 1 shl 16 or Applet.ARG_TYPE_LONG

    const val BITS_SCROLL = 2 shl 16 or Applet.ARG_TYPE_LONG

    const val BITS_LONG_DURATION = 3 shl 16 or Applet.ARG_TYPE_LONG

    const val LONG_TIME = 4 shl 16 or Applet.ARG_TYPE_LONG

    const val BITS_BOUNDS = 5 shl 16 or Applet.ARG_TYPE_LONG

    const val INT_COORDINATE = 1 shl 16 or Applet.ARG_TYPE_INT

    const val INT_INTERVAL = 2 shl 16 or Applet.ARG_TYPE_INT

    const val INT_INTERVAL_XY = 3 shl 16 or Applet.ARG_TYPE_INT

    const val INT_QUANTITY = 4 shl 16 or Applet.ARG_TYPE_INT

    const val INT_ROTATION = 5 shl 16 or Applet.ARG_TYPE_INT

    const val INT_TIME_OF_DAY = 6 shl 16 or Applet.ARG_TYPE_INT

    const val INT_MONTH = 7 shl 16 or Applet.ARG_TYPE_INT

    const val INT_DAY_OF_MONTH = 8 shl 16 or Applet.ARG_TYPE_INT

    const val INT_DAY_OF_WEEK = 9 shl 16 or Applet.ARG_TYPE_INT

    const val INT_HOUR_OF_DAY = 10 shl 16 or Applet.ARG_TYPE_INT

    const val INT_MIN_OR_SEC = 11 shl 16 or Applet.ARG_TYPE_INT

    const val INT_PERCENT = 12 shl 16 or Applet.ARG_TYPE_INT

    const val TEXT_PACKAGE_NAME = 1 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * A package name that may be left blank (meaning "any app").
     */
    const val TEXT_OPTIONAL_PACKAGE = 13 shl 16 or Applet.ARG_TYPE_TEXT

    const val TEXT_ACTIVITY = 2 shl 16 or Applet.ARG_TYPE_TEXT

    const val TEXT_PANE_TITLE = 3 shl 16 or Applet.ARG_TYPE_TEXT

    const val TEXT_GESTURES = 4 shl 16 or Applet.ARG_TYPE_TEXT

    const val TEXT_FILE_PATH = 5 shl 16 or Applet.ARG_TYPE_TEXT

    const val TEXT_FORMAT =
        6 shl 16 or Applet.ARG_TYPE_TEXT or MASK_IGNORE_VARIANT_TYPE_WHEN_MATCHING

    const val TEXT_VIBRATION_PATTERN = 7 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * A template image captured from the screen, stored as base64 PNG string.
     */
    const val TEXT_IMAGE = 8 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * AppOps permission mode: ALLOW / DENY / IGNORE.
     */
    const val INT_APP_OPS_MODE = 13 shl 16 or Applet.ARG_TYPE_INT

    /**
     * Audio stream type: media / ringtone / notification / voice call.
     */
    const val INT_VOLUME_STREAM = 14 shl 16 or Applet.ARG_TYPE_INT

    /**
     * Volume percentage, from -100 to 100.
     */
    const val INT_VOLUME_PERCENT = 15 shl 16 or Applet.ARG_TYPE_INT

    /**
     * A path of widget indexes like "-1:2:3" to locate a widget in the view tree.
     */
    const val INT_WIDGET_INDEXES = 16 shl 16 or Applet.ARG_TYPE_INT

    /**
     * File write mode: overwrite / append / clear-then-write.
     */
    const val INT_FILE_WRITE_MODE = 17 shl 16 or Applet.ARG_TYPE_INT

    /**
     * Loop return times for break/return rules.
     */
    const val INT_LOOP_RETURN_TIMES = 18 shl 16 or Applet.ARG_TYPE_INT

    /**
     * A relative position expression like "+1:-2" to navigate from a widget.
     */
    const val TEXT_WIDGET_RELATIVE = 9 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * An audio file path, e.g. for playing sound effects.
     */
    const val TEXT_AUDIO_FILE = 10 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * A list of keywords separated by whitespace.
     */
    const val TEXT_KEYWORDS = 11 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * An index path from the window root, e.g. "-1:2:3"
     * (negative = parent layer, positive = 1-based child index).
     */
    const val TEXT_WIDGET_INDEXES = 12 shl 16 or Applet.ARG_TYPE_TEXT

    /**
     * 取值只能是"是/否"的文本参数。用来替代引擎里并不存在的布尔参数类型。
     * 注意：A 分支原本把它放在 8 号位，而 B 分支的 8 号位是图片模板（TEXT_IMAGE），
     * 因此这里改放到 14 号位以避开冲突。
     */
    const val TEXT_YES_NO =
        14 shl 16 or Applet.ARG_TYPE_TEXT or MASK_IGNORE_VARIANT_TYPE_WHEN_MATCHING

    /**
     * 充电方式：位掩码，取值与 `BatteryManager.BATTERY_PLUGGED_*` 一致
     * （AC=1 / USB=2 / 无线=4 / 底座=8，0 表示未充电）。
     * 19 号位，避开上面已用的 1..18。
     */
    const val INT_CHARGING_TYPE = 19 shl 16 or Applet.ARG_TYPE_INT

    /**
     * 电池电量变化方向（0=任意 / 1=电量上升 / 2=电量下降），
     * 索引与 `battery_capacity_change_directions` 一致。
     * 20 号位，避开上面已用的 1..19。
     */
    const val INT_BATTERY_CHANGE_DIRECTION = 20 shl 16 or Applet.ARG_TYPE_INT

    /**
     * 一个蓝牙设备名（或 MAC 地址）的文本参数。
     *
     * 存在的唯一理由：让参数编辑器知道该弹出「已配对设备」列表做自动填充
     * （原版就是这个行为），而不是甩一个空文本框让用户手输设备名。
     * 它的底层类型就是 [Applet.ARG_TYPE_TEXT]，序列化形状与普通文本参数完全相同，
     * 所以已保存的任务 JSON 不受影响，也不会影响引用匹配
     * （[shouldIgnoreVariantTypeWhenMatching] 为 false，匹配语义与普通文本一致）。
     *
     * 21 号位，避开上面已用的 1..20。
     */
    const val TEXT_BLUETOOTH_NAME = 21 shl 16 or Applet.ARG_TYPE_TEXT

    fun shouldIgnoreVariantTypeWhenMatching(type: Int): Boolean {
        return type == NONE || type and MASK_IGNORE_VARIANT_TYPE_WHEN_MATCHING != 0
    }

    fun getRawType(variantType: Int): Int {
        return variantType and 0xFFFF
    }
}