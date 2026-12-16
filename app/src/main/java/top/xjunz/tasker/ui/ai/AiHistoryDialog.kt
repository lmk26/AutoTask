/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.ai

import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import top.xjunz.tasker.R
import top.xjunz.tasker.api.ai.AiConversationStore
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.databinding.DialogAiHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Read-only browser for kept AI conversations.
 *
 * The reason this exists: an AI-authored rule set is not reproducible. When a
 * generated task misbehaves days later, "what did I ask for, and what did the
 * tools actually run" is the only way to explain it - so the records are
 * browsable rather than write-only.
 *
 * @author chenyubo10665 2026/11/04
 */
class AiHistoryDialog : BaseDialogFragment<DialogAiHistoryBinding>() {

    override val isFullScreen: Boolean = false

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.tvTitle.text = R.string.ai_history.str
        render()
    }

    private fun render() {
        val root = binding.container
        root.removeAllViews()
        val entries = AiConversationStore.all()

        if (entries.isEmpty()) {
            root.addView(TextView(requireContext()).apply {
                text = R.string.ai_history_empty.str
                setPadding(0, 24, 0, 24)
            })
        } else {
            entries.forEach { entry -> root.addView(buildEntryView(entry)) }
            root.addView(TextView(requireContext()).apply {
                text = R.string.ai_history_clear.str
                setPadding(0, 24, 0, 8)
                setTextColor(android.graphics.Color.parseColor("#B3261E"))
                setOnClickListener { confirmClear() }
            })
        }
    }

    private fun buildEntryView(entry: AiConversationStore.Entry): View {
        val tv = TextView(requireContext())
        val sb = SpannableStringBuilder()
        sb.append(timeFormat.format(Date(entry.timestamp))).append("  ")
        val start = sb.length
        sb.append(entry.taskTitle)
        sb.setSpan(
            StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append("\n\n")
        if (entry.userRequest.isNotBlank()) {
            sb.append("需求：").append(entry.userRequest).append("\n")
        }
        if (entry.planTitle.isNotBlank()) {
            sb.append("方案：").append(entry.planTitle).append("\n")
        }
        if (entry.summary.isNotBlank()) {
            sb.append("要点：").append(entry.summary).append("\n")
        }
        if (entry.toolLog.isNotEmpty()) {
            sb.append("工具调用：\n")
            entry.toolLog.forEach { sb.append("  · ").append(it).append("\n") }
        }
        sb.append("\n")
        tv.text = sb
        tv.setTextIsSelectable(true)
        tv.setPadding(0, 12, 0, 12)
        tv.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        tv.setOnLongClickListener {
            MaterialAlertDialogBuilder(requireContext())
                .setMessage("删除这条记录？")
                .setPositiveButton(R.string.ai_history_delete) { _, _ ->
                    AiConversationStore.remove(entry.id)
                    render()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
        return tv
    }

    private fun confirmClear() {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage("清空全部 ${AiConversationStore.all().size} 条记录？")
            .setPositiveButton(R.string.ai_history_clear) { _, _ ->
                AiConversationStore.clear()
                toast(R.string.ai_history_cleared)
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
