/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.content.ClipData
import android.content.ClipboardManager
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboard
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboardBridge

/**
 * @author xjunz 2022/11/16
 */
object ClipboardManagerBridge : RuleClipboardBridge {

    fun copyToClipboard(text: CharSequence) {
        ContextBridge.getContext().getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(null, text))
    }

    /**
     * Reads the current primary clip text, or null when absent.
     */
    fun getClipboardText(): CharSequence? {
        val cm = ContextBridge.getContext().getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip ?: return null
        return if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(ContextBridge.getContext()) else null
    }

    /**
     * [RuleClipboardBridge] implementation for the rule clipboard. Kept on this existing bridge so
     * the app has exactly one place that talks to `ClipboardManager`.
     */
    override fun writeText(text: String) = copyToClipboard(text)

    override fun readText(): CharSequence? = getClipboardText()
}
