/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.ai

import android.os.Bundle
import android.view.View
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogBackupPolicyBinding
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.storage.BackupPolicy
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener

/**
 * Chooses how eagerly a task snapshot is kept before an AI rewrite.
 *
 * Default is "AI only": rewriting a whole task from a prompt is the case where
 * losing the previous version actually hurts, while snapshotting every save
 * would quietly double storage for people who never use AI.
 *
 * @author chenyubo10665 2026/11/04
 */
class BackupPolicyDialog : BaseDialogFragment<DialogBackupPolicyBinding>() {

    override val isFullScreen: Boolean = false

    var onChanged: (() -> Unit)? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.tvTitle.text = R.string.backup_policy.str

        binding.grpPolicy.check(
            when (Preferences.taskBackupPolicy) {
                BackupPolicy.NEVER -> R.id.btn_policy_never
                BackupPolicy.ALWAYS -> R.id.btn_policy_always
                else -> R.id.btn_policy_ai_only
            }
        )
        updateCurrentLabel()

        binding.grpPolicy.setOnCheckedChangeListener { _, checkedId ->
            Preferences.taskBackupPolicy = when (checkedId) {
                R.id.btn_policy_never -> BackupPolicy.NEVER
                R.id.btn_policy_always -> BackupPolicy.ALWAYS
                else -> BackupPolicy.AI_ONLY
            }
            updateCurrentLabel()
            onChanged?.invoke()
        }
        binding.btnDone.setNoDoubleClickListener { dismiss() }
    }

    private fun updateCurrentLabel() {
        binding.tvPolicyCurrent.text = BackupPolicy.label(Preferences.taskBackupPolicy)
    }
}
