/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.inspector.overlay

import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import top.xjunz.tasker.databinding.OverlayTrashBinBinding
import top.xjunz.tasker.task.inspector.FloatingInspector

/**
 * @author xjunz 2022/10/16
 */
class TrashBinOverlay(inspector: FloatingInspector) :
    FloatingInspectorOverlay<OverlayTrashBinBinding>(inspector) {

    override fun modifyLayoutParams(base: WindowManager.LayoutParams) {
        base.width = WindowManager.LayoutParams.MATCH_PARENT
    }

    fun isInside(overlay: FloatingInspectorOverlay<*>): Boolean {
        return overlay.layoutParams.y - overlay.rootView.height / 2 >= layoutParams.y - rootView.height / 2
    }

    fun layout() {
        rootView.doOnPreDraw {
            val insets = ViewCompat.getRootWindowInsets(rootView)
            val bottomInset = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            // Keep the trash bin above the navigation bar so that it stays reachable.
            layoutParams.y = vm.windowHeight / 2 - it.height / 2 - bottomInset
            updateViewLayout()
        }
    }

    fun fadeIn() {
        rootView.isVisible = true
        rootView.animate().alpha(1F).start()
    }

    fun fadeOut() {
        rootView.animate().alpha(0F).withEndAction {
            rootView.isVisible = false
        }.start()
    }

}