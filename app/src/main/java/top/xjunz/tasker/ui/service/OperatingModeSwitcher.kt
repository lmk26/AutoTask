/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.service

import android.content.Context
import androidx.appcompat.app.AlertDialog
import top.xjunz.tasker.R
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.service.OperatingMode
import top.xjunz.tasker.ui.main.MainViewModel

/**
 * Shows a compact dialog to switch the operating mode in place, so that the user can
 * switch between the privilege mode and the accessibility mode without leaving the
 * current page.
 *
 * @author xjunz 2022/07/23
 */
fun showOperatingModeSwitcher(context: Context, viewModel: MainViewModel) {
    val modes = arrayOf(OperatingMode.Privilege, OperatingMode.Root, OperatingMode.Accessibility)
    AlertDialog.Builder(context)
        .setTitle(R.string.operating_mode)
        .setSingleChoiceItems(
            modes.map { it.name }.toTypedArray(),
            modes.indexOf(OperatingMode.CURRENT)
        ) { dialog, which ->
            dialog.dismiss()
            val mode = modes[which]
            if (mode != OperatingMode.CURRENT) {
                viewModel.setCurrentOperatingMode(mode)
                toast(R.string.format_operating_mode_switched.format(mode.name))
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
