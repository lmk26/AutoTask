/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.editor

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import top.xjunz.shared.ktx.casted
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogSnapshotSelectorBinding
import top.xjunz.tasker.databinding.ItemTaskSnapshotBinding
import top.xjunz.tasker.ktx.*
import top.xjunz.tasker.ui.base.BaseBottomSheetDialog
import top.xjunz.tasker.ui.base.inlineAdapter
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.formatMinSecMills
import top.xjunz.tasker.util.formatTime

/**
 * @author xjunz 2023/01/26
 */

@SuppressLint("SetTextI18n")
class TaskSnapshotSelectorDialog : BaseBottomSheetDialog<DialogSnapshotSelectorBinding>() {

    private val gvm by lazy {
        requireParentFragment().casted<FlowEditorDialog>().gvm
    }

    private val adapter by lazy {
        inlineAdapter(gvm.allSnapshots.require(), ItemTaskSnapshotBinding::class.java, {
            binding.root.setNoDoubleClickListener {
                gvm.currentSnapshotIndex.value = bindingAdapterPosition
                dismiss()
            }
        }) { binding, index, snapshot ->
            binding.root.isSelected = gvm.currentSnapshotIndex eq index
            binding.tvInfo.text = if (snapshot.isSuccessful && snapshot.duration != 0) {
                R.string.format_task_snapshot_info_2.formatAsHtml(
                    snapshot.startTimestamp.formatTime(), formatMinSecMills(snapshot.duration)
                )
            } else {
                snapshot.startTimestamp.formatTime()
            }

            if (snapshot.isRunning) {
                binding.ivResult.contentDescription = R.string.running.str
                binding.ivResult.setImageResource(R.drawable.ic_help_24px)
            } else if (snapshot.isSuccessful) {
                binding.ivResult.contentDescription = R.string.succeeded.str
                binding.ivResult.setImageResource(R.drawable.ic_check_circle_24px)
            } else {
                binding.ivResult.contentDescription = R.string.failed.str
                binding.ivResult.setImageResource(R.drawable.ic_cancel_24px)
            }
            // Why it failed, right next to the red cross. Until now this row said only "failed",
            // so the cause (an action's stderr value, or the exception) was invisible unless the
            // user opened the run in the editor and hunted for the failing applet by hand.
            // TaskSnapshot.failureReason() is already flattened and capped at
            // MAX_FAILURE_REASON_CHARS; maxLines=2 + ellipsize in the item layout keeps a long
            // reason from growing the row. Hidden for runs that did not fail, so the compact
            // list stays compact.
            val reason = if (!snapshot.isRunning && !snapshot.isSuccessful) {
                snapshot.failureReason()
            } else {
                null
            }
            binding.tvFailureReason.isVisible = reason != null
            binding.tvFailureReason.text = reason
            binding.tvNumber.text = (index + 1).toString()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        observe(gvm.allSnapshots) {
            binding.rvSnapshot.adapter = adapter
        }
        observeNotNull(gvm.currentSnapshotIndex) {
            binding.rvSnapshot.scrollPositionToCenterVertically(it, true)
        }
    }
}