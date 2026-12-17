/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import android.graphics.Rect
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.GravityInt
import top.xjunz.shared.utils.illegalArgument
import top.xjunz.tasker.R
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.Criterion
import top.xjunz.tasker.engine.applet.criterion.createCriterion
import top.xjunz.tasker.engine.applet.criterion.equalCriterion
import top.xjunz.tasker.engine.applet.criterion.propertyCriterion
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.BoundsCriterion
import top.xjunz.tasker.task.applet.criterion.NumberRangeCriterion.Companion.numberRangeCriterion
import top.xjunz.tasker.task.applet.flow.UiObjectTarget
import top.xjunz.tasker.task.applet.value.Distance
import top.xjunz.tasker.task.applet.value.VariantArgType
import top.xjunz.tasker.engine.applet.criterion.booleanCriterion

/**
 * @author xjunz 2022/09/27
 */
class UiObjectCriterionRegistry(id: Int) : AppletOptionRegistry(id) {


    private inline fun <reified V : Any> nodeEqualCriterion(
        crossinline mapper: (AccessibilityNodeInfo) -> V?
    ): Criterion<UiObjectTarget, V> {
        return equalCriterion {
            mapper(it.source)
        }
    }

    private inline fun nodeTextCriterion(crossinline matcher: (String?, String) -> Boolean?)
            : Criterion<UiObjectTarget, String> {
        return createCriterion { t, v ->
            AppletResult.resultOf(t.source.text?.toString()) {
                matcher(it, v) == true
            }
        }
    }

    private inline fun nodePropertyCriterion(crossinline matcher: (AccessibilityNodeInfo) -> Boolean)
            : Applet {
        return propertyCriterion<UiObjectTarget> {
            matcher(it.source)
        }
    }

    private fun uiObjectBoundsCriterion(@GravityInt direction: Int): BoundsCriterion<UiObjectTarget> {
        return BoundsCriterion(direction) { ctx, scope, unit ->
            val childRect = Rect()
            var parentRect: Rect? = null
            val node = ctx.source
            node.getBoundsInScreen(childRect)
            val delta = when (scope) {
                Distance.SCOPE_NONE -> {
                    when (direction) {
                        // Width
                        Gravity.FILL_HORIZONTAL -> childRect.width()
                        // Height
                        Gravity.FILL_VERTICAL -> childRect.height()
                        else -> illegalArgument("direction", direction)
                    }
                }

                Distance.SCOPE_PARENT -> {
                    parentRect = Rect()
                    node.parent.getBoundsInScreen(parentRect)
                    when (direction) {
                        Gravity.START -> childRect.left - parentRect.left
                        Gravity.END -> childRect.right - parentRect.right
                        Gravity.TOP -> childRect.top - parentRect.top
                        Gravity.BOTTOM -> childRect.bottom - parentRect.bottom
                        else -> illegalArgument("direction", direction)
                    }
                }

                Distance.SCOPE_SCREEN -> when (direction) {
                    Gravity.START -> childRect.left
                    Gravity.END -> childRect.right
                    Gravity.TOP -> childRect.top
                    Gravity.BOTTOM -> childRect.bottom
                    else -> illegalArgument("direction", direction)
                }

                else -> illegalArgument("scope", scope)
            }.toFloat()
            when (unit) {
                Distance.UNIT_DP -> delta / ctx.density
                Distance.UNIT_PX -> delta
                Distance.UNIT_SCREEN_WIDTH -> delta / ctx.screenWidthPixels
                Distance.UNIT_SCREEN_HEIGHT -> delta / ctx.screenHeightPixels
                Distance.UNIT_PARENT_WIDTH -> delta / parentRect!!.width()
                Distance.UNIT_PARENT_HEIGHT -> delta / parentRect!!.height()
                else -> illegalArgument("unit", unit)
            }
        }
    }

    private fun Float.toIntOrKeep(): Number {
        if (this % 1 == 0F) {
            return toInt()
        }
        return this
    }

    private val distanceDescriber: (Any?) -> CharSequence = { raw ->
        val d: Distance? = when (raw) {
            is Distance -> raw
            is Long -> Distance.parse(raw)
            is Number -> Distance.parse(raw.toLong())
            else -> null
        }
        if (d == null) {
            R.string.no_limit.str
        } else {
            val start = d.rangeStart
            val stop = d.rangeEnd
            if (start == null && stop == null) {
                R.string.no_limit.str
            } else {
                val value = when {
                    start == null && stop != null ->
                        R.string.format_less_than.format(stop.toIntOrKeep())

                    stop == null && start != null ->
                        R.string.format_larger_than.format(start.toIntOrKeep())

                    start == stop -> R.string.format_equals_to.format(start!!.toIntOrKeep())
                    else -> R.string.format_range.format(start!!.toIntOrKeep(), stop!!.toIntOrKeep())
                }
                val unit = when (d.unit) {
                    Distance.UNIT_PX -> R.string.px.str
                    Distance.UNIT_DP -> R.string.dip.str
                    Distance.UNIT_SCREEN_WIDTH -> R.string.screen_width.str
                    Distance.UNIT_SCREEN_HEIGHT -> R.string.screen_height.str
                    Distance.UNIT_PARENT_WIDTH -> R.string.parent_width.str
                    Distance.UNIT_PARENT_HEIGHT -> R.string.parent_height.str
                    else -> illegalArgument()
                }
                if (d.scope == Distance.SCOPE_NONE) {
                    "%s%s".format(value, unit)
                } else {
                    val scope = when (d.scope) {
                        Distance.SCOPE_SCREEN -> R.string.screen.str
                        Distance.SCOPE_PARENT -> R.string.parent_node.str
                        else -> illegalArgument()
                    }
                    "%s%s(%s)".format(value, unit, R.string.relative_to.str + scope)
                }
            }
        }
    }

    // Type
    @AppletOrdinal(0x00_00)
    val isType = appletOption(R.string.with_ui_object_type) {        nodeEqualCriterion {
            it.className?.toString()
        }
    }.withPresetArray(R.array.a11y_class_names, R.array.a11y_class_full_names)
        .withAnonymousSingleValueArgument<String>()

    // ID
    @AppletOrdinal(0x00_01)
    val withId = appletOption(R.string.with_ui_object_id) {        nodeEqualCriterion {
            it.viewIdResourceName
        }
    }.withAnonymousSingleValueArgument<String>()

    // Text
    @AppletOrdinal(0x01_00)
    val textEquals = invertibleAppletOption(R.string.with_text) {
        nodeEqualCriterion {
            it.text?.toString()
        }
    }.withAnonymousSingleValueArgument<String>()

    @AppletOrdinal(0x01_01)
    val textStartsWith = invertibleAppletOption(R.string.text_starts_with) {
        nodeTextCriterion { t, v ->
            t?.startsWith(v)
        }
    }.withAnonymousSingleValueArgument<String>()

    @AppletOrdinal(0x01_02)
    val textEndsWith = invertibleAppletOption(R.string.text_ends_with) {
        nodeTextCriterion { t, v ->
            t?.endsWith(v)
        }
    }.withAnonymousSingleValueArgument<String>()

    @AppletOrdinal(0x01_03)
    val textLengthRange = appletOption(R.string.in_length_range) {
        numberRangeCriterion<UiObjectTarget, Int> {
            it.source.text?.length ?: -1
        }
    }.withValueArgument<Int>(R.string.in_length_range, VariantArgType.INT_QUANTITY, true)
        .withDefaultRangeDescriber()

    @AppletOrdinal(0x01_04)
    val textContains = appletOption(R.string.contains_text) {
        nodeTextCriterion { t, v ->
            t?.contains(v)
        }
    }.withAnonymousSingleValueArgument<String>()

    @AppletOrdinal(0x01_05)
    val textPattern = invertibleAppletOption(R.string.text_matches_pattern) {
        nodeTextCriterion { t, v ->
            t?.matches(Regex(v))
        }
    }.withAnonymousSingleValueArgument<String>()

    @AppletOrdinal(0x01_06)
    val contentDesc = appletOption(R.string.content_desc) {
        nodeEqualCriterion {
            it.contentDescription?.toString()
        }
    }.withTitleModifier("Content Description")
        .withAnonymousSingleValueArgument<String>()

    // Properties
    @AppletOrdinal(0x02_00)
    val isClickable = invertibleAppletOption(R.string.is_clickable) {
        nodePropertyCriterion {
            it.isClickable
        }
    }

    @AppletOrdinal(0x02_01)
    val isLongClickable = invertibleAppletOption(R.string.is_long_clickable) {
        nodePropertyCriterion {
            it.isLongClickable
        }
    }

    @AppletOrdinal(0x02_02)
    val isEditable = invertibleAppletOption(R.string.is_editable) {
        nodePropertyCriterion {
            it.isEditable
        }
    }.withTitleModifier("Editable")

    @AppletOrdinal(0x02_03)
    val isEnabled = invertibleAppletOption(R.string.is_enabled) {
        nodePropertyCriterion {
            it.isEnabled
        }
    }.withTitleModifier("Enabled")

    @AppletOrdinal(0x02_04)
    val isCheckable = invertibleAppletOption(R.string.is_checkable) {
        nodePropertyCriterion {
            it.isCheckable
        }
    }.withTitleModifier("Checkable")

    @AppletOrdinal(0x02_05)
    val isChecked = invertibleAppletOption(R.string.is_checked) {
        nodePropertyCriterion {
            it.isChecked
        }
    }.withTitleModifier("Checked")

    @AppletOrdinal(0x02_06)
    val isSelected = invertibleAppletOption(R.string.is_selected) {
        nodePropertyCriterion {
            it.isSelected
        }
    }.withTitleModifier("Selected")

    @AppletOrdinal(0x0207)
    val isScrollable = invertibleAppletOption(R.string.is_scrollable) {
        nodePropertyCriterion {
            it.isScrollable
        }
    }.withTitleModifier("Scrollable")

    @AppletOrdinal(0x0208)
    val childCount = invertibleAppletOption(R.string.child_node_count_in_range) {
        numberRangeCriterion<UiObjectTarget, Int> {
            it.source.childCount
        }
    }.withValueArgument<Int>(
        R.string.not_child_node_count_in_range,
        VariantArgType.INT_QUANTITY,
        true
    ).withDefaultRangeDescriber()

    // Position
    @AppletOrdinal(0x0300)
    val left = appletOption(R.string.left_margin) {
        uiObjectBoundsCriterion(Gravity.START)
    }.withValueArgument<Long>(R.string.left_margin, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    @AppletOrdinal(0x0301)
    val right = appletOption(R.string.right_margin) {
        uiObjectBoundsCriterion(Gravity.END)
    }.withValueArgument<Long>(R.string.right_margin, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    @AppletOrdinal(0x0302)
    val top = appletOption(R.string.top_margin) {
        uiObjectBoundsCriterion(Gravity.TOP)
    }.withValueArgument<Long>(R.string.top_margin, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    @AppletOrdinal(0x0303)
    val bottom = appletOption(R.string.bottom_margin) {
        uiObjectBoundsCriterion(Gravity.BOTTOM)
    }
        .withValueArgument<Long>(R.string.bottom_margin, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    @AppletOrdinal(0x0304)
    val width = appletOption(R.string.width) {
        uiObjectBoundsCriterion(Gravity.FILL_HORIZONTAL)
    }
        .withValueArgument<Long>(R.string.width, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    @AppletOrdinal(0x0305)
    val height = appletOption(R.string.height) {
        uiObjectBoundsCriterion(Gravity.FILL_VERTICAL)
    }
        .withValueArgument<Long>(R.string.height, VariantArgType.BITS_BOUNDS)
        .withSingleValueDescriber(distanceDescriber)

    // Hierarchy
    @AppletOrdinal(0x0400)
    val isChildIndexInParent = appletOption(R.string.child_index_in_parent) {
        nodeEqualCriterion<Int> { node ->
            val parent = node.parent
            if (parent == null) {
                null
            } else {
                var index = -1
                for (i in 0 until parent.childCount) {
                    if (parent.getChild(i) == node) {
                        index = i + 1
                        break
                    }
                }
                if (index == -1) null else index
            }
        }
    }.withValueArgument<Int>(R.string.node_index_in_parent, VariantArgType.INT_QUANTITY)
        .withSingleValueDescriber<Int> {
            R.string.format_child_index_in_parent.format(it.toString().foreColored())
        }

    @AppletOrdinal(0x0401)
    val isDepthInRoot = appletOption(R.string.depth_in_root) {
        nodeEqualCriterion<Int> { node ->
            var depth = 0
            var parent = node.parent
            while (parent != null) {
                depth++
                parent = parent.parent
            }
            depth
        }
    }.withValueArgument<Int>(R.string.node_depth, VariantArgType.INT_QUANTITY)
        .withSingleValueDescriber<Int> {
            R.string.format_depth_in_root.format(it.toString().foreColored())
        }

    @AppletOrdinal(0x0402)
    val isExactChildCount = appletOption(R.string.exact_child_count) {
        nodeEqualCriterion<Int> {
            it.childCount
        }
    }.withValueArgument<Int>(R.string.child_node_count, VariantArgType.INT_QUANTITY)
        .withSingleValueDescriber<Int> {
            R.string.format_exact_child_count.format(it.toString().foreColored())
        }

    /**
     * Search-speed toggle attached to a UI-object rule.
     *
     * Field name must stay `optSearchPerformance`: the original app stores this condition as
     * `0x16/9973`, which is `"optSearchPerformance".hashCode() and 0xFFFF` in this registry.
     * The value is consumed by `ContainsUiObject` (arg index
     * [top.xjunz.tasker.task.applet.flow.ContainsUiObject.ARG_OPTIMIZE_SPEED]); declared here so
     * the editor can render and toggle it.
     */
    @AppletOrdinal(0x0403)
    val optSearchPerformance = invertibleAppletOption(R.string.optimize_search_speed) {
        booleanCriterion { true }
    }

    /**
     * Matches the 1-based child-index path from the window root to this node (e.g. "1-1-2-4-1").
     *
     * Field name must stay `indexesInRoot`: the original app stores this condition as
     * `0x16/23751`, which is `"indexesInRoot".hashCode() and 0xFFFF` in this registry.
     */
    @AppletOrdinal(0x0404)
    val indexesInRoot = invertibleAppletOption(R.string.node_index_in_tree) {
        nodeEqualCriterion<String> { node ->
            val path = ArrayList<Int>()
            var current: AccessibilityNodeInfo? = node
            while (current != null) {
                val parent = current.parent ?: break
                var idx = -1
                for (i in 0 until parent.childCount) {
                    if (parent.getChild(i) == current) {
                        idx = i + 1
                        break
                    }
                }
                if (idx == -1) return@nodeEqualCriterion null
                path.add(idx)
                current = parent
            }
            if (path.isEmpty()) null else path.asReversed().joinToString("-")
        }
    }.withAnonymousSingleValueArgument<String>()

    override val categoryNames: IntArray =
        intArrayOf(
            R.string.type, R.string.text, R.string.property, R.string.position, R.string.hierarchy
        )
}
