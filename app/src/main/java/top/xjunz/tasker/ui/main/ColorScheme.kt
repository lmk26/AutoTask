/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.content.res.ColorStateList
import android.content.res.Resources.Theme
import android.util.SparseArray
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.app
import top.xjunz.tasker.ktx.attrColor
import top.xjunz.tasker.ktx.attrColorStateList
import top.xjunz.tasker.ktx.attrId

/**
 * @author xjunz 2022/09/10
 */
object ColorScheme {

    private val colors = SparseArray<Any>()

    /**
     * Theme the cached values were resolved against.
     *
     * The cache must be invalidated whenever the *theme* changes, not only when the
     * process's UI goes away. Night-mode switching recreates the Activity through a
     * configuration change, and [release] is deliberately skipped in
     * `MainActivity.onDestroy` for `isChangingConfigurations` (rotation, font size,
     * locale). That kept a light-theme `colorTertiaryContainer` cached while the
     * recreated Activity used the dark theme -- the flow editor's comment block then
     * rendered dark-theme text (`#FFB597`) on a light-theme peach background.
     *
     * Comparing the resolved theme identity fixes that without giving up the cache:
     * the theme survives rotation/font-size changes (identity unchanged, cache kept)
     * but is a different instance after a night-mode switch (cache dropped).
     */
    private var cachedTheme: Theme? = null

    fun release() {
        colors.clear()
        cachedTheme = null
    }

    /** A cached colour list is only valid for the theme it was resolved from. */
    private fun ensureTheme() {
        val current = app.appTheme
        if (current !== cachedTheme) {
            colors.clear()
            cachedTheme = current
        }
    }

    private inline fun <V> getOrPut(key: Int, block: () -> V): V {
        ensureTheme()
        var cache = colors[key]
        if (cache == null) {
            cache = block()
            colors.put(key, cache)
        }
        return cache.casted()
    }

    private fun getAttrColor(@AttrRes attr: Int): Int {
        return getOrPut(attr) {
            attr.attrColor
        }
    }

    private fun getAttrColorStateList(@AttrRes attr: Int): ColorStateList {
        return getOrPut(attr) {
            attr.attrColorStateList
        }
    }

    // Looked up by name: these M3 theme attributes are split between AppCompat
    // and Material Components and have moved between library versions.
    @get:ColorInt
    val colorError: Int
        get() = getAttrColor("colorError".attrId)

    @get:ColorInt
    val textColorDisabled: Int
        get() = getOrPut("textColorDisabled".hashCode()) {
            android.R.attr.textColorTertiary.attrColorStateList.getColorForState(
                intArrayOf(-android.R.attr.state_enabled), -1
            )
        }

    val textColorPrimary: ColorStateList
        get() = getAttrColorStateList(android.R.attr.textColorPrimary)

    @get:ColorInt
    val colorTertiaryContainer: Int
        get() = getAttrColor("colorTertiaryContainer".attrId)

    @get:ColorInt
    val colorPrimary: Int
        get() = getAttrColor("colorPrimary".attrId)

    @get:ColorInt
    val colorOnSurface: Int
        get() = getAttrColor("colorOnSurface".attrId)

    @get:ColorInt
    val colorSurface: Int
        get() = getAttrColor("colorSurface".attrId)

    @get:ColorInt
    val colorPrimaryContainer
        get() = getAttrColor("colorPrimaryContainer".attrId)
}