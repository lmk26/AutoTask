/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.task

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.LayoutProgressBinding

/**
 * A small progress wrapper that can switch between spinner and batch modes.
 *
 * Legacy-import conversion has two shapes: one file (nothing to count, so the
 * honest answer is a spinner) and a bundle of many tasks (a counter, so the
 * user can see it moving). Rather than two dialog implementations, one object
 * flips modes at runtime.
 *
 * @author chenyubo10665 2026/11/05
 */
class ImportProgressDialog(private val context: Context, private val title: String) {

    private val binding = LayoutProgressBinding.inflate(LayoutInflater.from(context))

    private var dialog: Dialog? = null

    private var determinate = false

    fun show(): ImportProgressDialog {
        setIndeterminate()
        dialog = MaterialAlertDialogBuilder(context)
            .setView(binding.root)
            .setCancelable(false)
            .setTitle(title)
            .create()
        dialog?.show()
        return this
    }

    fun setIndeterminate() {
        determinate = false
        binding.progressIndicator.isIndeterminate = true
        binding.tvCurrentPercent.text = ""
    }

    /** Switches to a counted bar for a batch of [total] tasks. */
    fun switchToDeterminate(total: Int) {
        if (total <= 0) return
        determinate = true
        binding.progressIndicator.isIndeterminate = false
        binding.progressIndicator.max = total
        binding.progressIndicator.progress = 0
        binding.tvCurrentPercent.text =
            context.getString(R.string.legacy_import_progress, 0, total)
    }

    fun updateProgress(done: Int, total: Int) {
        if (!determinate || total <= 0) return
        binding.progressIndicator.progress = done
        binding.tvCurrentPercent.text =
            context.getString(R.string.legacy_import_progress, done, total)
    }

    fun dismiss() {
        try { dialog?.dismiss() } catch (_: Throwable) {}
        dialog = null
    }
}
