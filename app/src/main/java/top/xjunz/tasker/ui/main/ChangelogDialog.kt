/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroupOverlay
import android.webkit.WebView
import androidx.core.text.HtmlCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import top.xjunz.tasker.BuildConfig
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.databinding.DialogChangelogBinding
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener

/**
 * The "what's new" celebration dialog, resurrecting the original author's
 * post-update ritual: a confetti cannon over the changelog of the version
 * the user just updated to.
 *
 * The changelog body is rendered **natively** from a small HTML snippet
 * shipped inside the APK (`assets/changelog/<versionName>.html`), so it is
 * immune to the dead update server *and* to the ancient WebView on old
 * devices. If a build ships without a matching page, [maybeShow] simply
 * records the version and shows nothing. The confetti overlay is best-effort:
 * devices whose WebView cannot boot (Android 7 stock WebView without
 * `RenderProcessGoneDetail`, etc.) just skip the fireworks silently.
 *
 * @author chenyubo10665 2026/11/01
 */
class ChangelogDialog : BaseDialogFragment<DialogChangelogBinding>() {

    override val isFullScreen: Boolean = false

    companion object {

        private const val CANNON_PAGE = "file:///android_asset/index-cannon.html"

        private const val CANNON_LIFETIME_MILLS = 6000L

        fun changelogAsset(versionName: String) = "changelog/$versionName.html"

        private fun changelogBody(versionName: String): String? {
            return runCatching {
                app.assets.open(changelogAsset(versionName)).use { stream ->
                    stream.readBytes().toString(Charsets.UTF_8)
                }
            }.getOrNull()
        }

        /**
         * Shows the dialog once per installed version. Call from `onCreate`.
         * A fresh install (privacy policy not yet acknowledged) only records
         * the version: the celebration is an *update* ritual, and stacking it
         * over the privacy dialog would be a mess.
         */
        fun maybeShow(activity: MainActivity) {
            if (Preferences.recordedVersionCode == BuildConfig.VERSION_CODE) return
            Preferences.recordedVersionCode = BuildConfig.VERSION_CODE
            if (!Preferences.privacyPolicyAcknowledged) return
            if (changelogBody(BuildConfig.VERSION_NAME) == null) return
            ChangelogDialog().show(activity.supportFragmentManager)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        isCancelable = true
        binding.tvHeader.text = "🎉 v" + BuildConfig.VERSION_NAME
        val body = changelogBody(BuildConfig.VERSION_NAME)
        binding.tvChangelog.text = parseChangelog(body)
        // The update-check dialog may also want to show; the celebration is
        // the one the user asked for, so it takes precedence visually and
        // the update prompt simply stacks on top of it later.
        binding.btnAck.setNoDoubleClickListener { dismiss() }
        binding.btnQuit.isVisible = false
        binding.btnQuit.setNoDoubleClickListener { requireActivity().finish() }
        launchConfetti()
    }

    /**
     * The bundled page is a fragment list (`<h3>` sections + `<li>` bullets).
     * Render it with the platform HTML engine into the dialog's TextViews;
     * a null/blank body just leaves the list empty.
     */
    private fun parseChangelog(html: String?): CharSequence {
        if (html.isNullOrBlank()) return R.string.nothing_here.str
        val styled = html
            .replace("<li>", "<li>• ")
            .replace("</li>", "<br/>")
            .replace("<h3>", "<b><font color='#00696e'>")
            .replace("</h3>", "</font></b><br/>")
        return HtmlCompat.fromHtml(styled, HtmlCompat.FROM_HTML_MODE_COMPACT)
    }

    /**
     * Fires the confetti cannon over the whole dialog window, the same
     * transparent-WebView-on-the-overlay trick the purchase dialog uses for
     * its payment confetti. Best-effort: constructing or drawing the WebView
     * may throw on ancient systems, which simply means no fireworks.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun launchConfetti() {
        try {
            val webView = WebView(requireContext()).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                setBackgroundColor(Color.TRANSPARENT)
                isClickable = false
                isFocusable = false
            }
            val host = binding.root.rootView
            webView.measure(
                View.getDefaultSize(host.width, View.MeasureSpec.EXACTLY),
                View.getDefaultSize(host.height, View.MeasureSpec.EXACTLY)
            )
            webView.layout(0, 0, host.width, host.height)
            (host.overlay as ViewGroupOverlay).add(webView)
            webView.doOnPreDraw {
                try { webView.loadUrl(CANNON_PAGE) } catch (_: Throwable) {}
            }
            host.postDelayed({
                try { (host.overlay as ViewGroupOverlay).remove(webView) } catch (_: Throwable) {}
                try { webView.destroy() } catch (_: Throwable) {}
            }, CANNON_LIFETIME_MILLS)
        } catch (_: Throwable) {}
    }
}
