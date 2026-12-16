/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.editor

import android.os.Bundle
import androidx.annotation.StringRes
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogRuleInfoBinding
import top.xjunz.tasker.ktx.doWhenCreated
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.option.AppletOption
import top.xjunz.tasker.task.applet.option.descriptor.ArgumentDescriptor
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener

/**
 * Shows the details of an applet rule: name, arguments, results,
 * invertibility, API restriction, shizuku-only, etc.
 *
 * @author xjunz 2024/11/10
 */
class RuleInfoDialog : BaseDialogFragment<DialogRuleInfoBinding>() {

    override val isFullScreen: Boolean = false

    private lateinit var option: AppletOption

    private lateinit var ruleTitle: CharSequence

    fun init(ruleTitle: CharSequence, option: AppletOption): RuleInfoDialog = doWhenCreated {
        this.ruleTitle = ruleTitle
        this.option = option
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.tvTitle.text = ruleTitle
        binding.btnClose.setNoDoubleClickListener {
            dismiss()
        }
        val container = binding.container
        addInfoRow(container, R.string.rule_name, ruleTitle.toString())
        if (option.arguments.isNotEmpty()) {
            addSection(container, R.string.rule_arguments)
            option.arguments.forEach { arg ->
                addInfoRow(container, arg.name, describeArg(arg))
            }
        }
        if (option.results.isNotEmpty()) {
            addSection(container, R.string.rule_results)
            option.results.forEach { result ->
                addInfoRow(container, result.name, result.valueType.simpleName)
            }
        }
        addSection(container, R.string.rule_properties)
        addInfoRow(container, R.string.invertible, textOf(option.isInvertible))
        addInfoRow(container, R.string.reference_only, textOf(option.isShizukuOnly))
        if (option.minApiLevel != -1) {
            addInfoRow(
                container, R.string.min_api_level,
                R.string.format_min_api_level.format(option.minApiLevel).toString()
            )
        }
    }

    private fun describeArg(arg: ArgumentDescriptor): String {
        return when {
            arg.isReferenceOnly -> R.string.reference.str.toString()
            arg.isValueOnly -> R.string.value.str.toString()
            else -> R.string.value_or_reference.str.toString()
        }
    }

    private fun textOf(value: Boolean): String {
        return (if (value) R.string.yes else R.string.no).str.toString()
    }

    private fun addSection(container: LinearLayout, title: Int) {
        val tv = TextView(requireContext()).apply {
            text = getString(title)
            textSize = 16f
            setTextColor(0xFF_8A_8A_8A.toInt())
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(12)
        }
        container.addView(tv, lp)
    }

    private fun addInfoRow(container: LinearLayout, @StringRes key: Int, value: String) {
        addInfoRow(container, getString(key), value)
    }

    private fun addInfoRow(container: LinearLayout, key: CharSequence, value: String) {
        val row = TextView(requireContext()).apply {
            text = buildString {
                append(key)
                append(": ")
                append(value)
            }
            textSize = 14f
        }
        container.addView(row)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}