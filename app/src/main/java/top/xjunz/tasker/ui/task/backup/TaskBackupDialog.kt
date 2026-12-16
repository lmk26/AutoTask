/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.task.backup

import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogAiHistoryBinding
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.task.storage.TaskBackupStore
import top.xjunz.tasker.ui.base.BaseDialogFragment
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lists every snapshot kept for a task, with per-item restore and delete.
 *
 * Deleting a snapshot is deliberately separate from deleting the task: users
 * asked to reclaim space taken by old backups without losing the task itself,
 * and the two actions must not be one accidental tap apart.
 *
 * @author chenyubo10665 2026/11/05
 */
class TaskBackupDialog : BaseDialogFragment<DialogAiHistoryBinding>() {

    override val isFullScreen: Boolean = false

    lateinit var task: XTask

    /** Notified after the live task file changed, so the host can reload it. */
    var onTaskRestored: (() -> Unit)? = null

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.tvTitle.text = R.string.backup_list_title.str
        render()
    }

    private fun render() {
        val root = binding.container
        root.removeAllViews()
        val items = TaskBackupStore.list(task)

        root.addView(row(getString(R.string.backup_manual), danger = false) {
            val made = TaskBackupStore.backup(task, getString(R.string.backup_manual))
            if (made != null) toast(R.string.backup_done) else toast(R.string.backup_none)
            render()
        })

        if (items.isEmpty()) {
            root.addView(TextView(requireContext()).apply {
                text = R.string.backup_none.str
                setPadding(0, 16, 0, 16)
            })
            return
        }

        items.forEach { item -> root.addView(snapshotRow(item)) }
        root.addView(row(getString(R.string.backup_delete_all), danger = true) {
            confirmDeleteAll(items)
        })
    }

    private fun snapshotRow(item: TaskBackupStore.Item): View {
        val tv = TextView(requireContext())
        val sizeKb = (item.sizeBytes / 1024).coerceAtLeast(1)
        tv.text = "%s\n%s · %d KB".format(stamp.format(Date(item.timestamp)), item.reason, sizeKb)
        tv.setPadding(0, 24, 0, 24)
        tv.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        tv.setOnClickListener { showItemActions(item) }
        return tv
    }

    private fun showItemActions(item: TaskBackupStore.Item) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(stamp.format(Date(item.timestamp)) + "  ·  " + item.reason)
            .setItems(
                arrayOf(getString(R.string.backup_restore), getString(R.string.backup_delete))
            ) { _, which ->
                if (which == 0) restore(item) else confirmDelete(item)
            }
            .show()
    }

    private fun restore(item: TaskBackupStore.Item) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.backup_restore_confirm)
            .setPositiveButton(R.string.backup_restore) { _, _ ->
                if (TaskBackupStore.restore(task, item)) {
                    toast(R.string.backup_restored)
                    onTaskRestored?.invoke()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(item: TaskBackupStore.Item) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(R.string.backup_delete_confirm)
            .setPositiveButton(R.string.backup_delete) { _, _ ->
                TaskBackupStore.delete(task, item)
                toast(R.string.backup_deleted)
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteAll(items: List<TaskBackupStore.Item>) {
        MaterialAlertDialogBuilder(requireContext())
            .setMessage(getString(R.string.backup_delete_all_confirm, items.size))
            .setPositiveButton(R.string.backup_delete_all) { _, _ ->
                items.forEach { TaskBackupStore.delete(task, it) }
                toast(R.string.backup_deleted)
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun row(label: String, danger: Boolean, onClick: () -> Unit): View =
        TextView(requireContext()).apply {
            text = label
            setPadding(0, 24, 0, 24)
            if (danger) setTextColor(android.graphics.Color.parseColor("#B3261E"))
            setOnClickListener { onClick() }
        }
}
