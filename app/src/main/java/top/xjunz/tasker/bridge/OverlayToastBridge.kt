/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.bridge

import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.transition.Transition
import android.transition.TransitionManager
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets.Side
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.content.Context
import android.content.ContextWrapper
import android.widget.TextView
import androidx.core.os.postDelayed
import androidx.core.transition.doOnEnd
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.google.android.material.transition.platform.MaterialSharedAxis
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.OverlayToastBinding
import top.xjunz.tasker.isAppProcess
import top.xjunz.tasker.isPrivilegedProcess
import top.xjunz.tasker.ktx.italic
import top.xjunz.tasker.service.A11yAutomatorService
import top.xjunz.tasker.ui.widget.DrawBoundsFrameLayout
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * @author xjunz 2023/02/01
 */
class OverlayToastBridge(looper: Looper) {

    companion object {
        private const val QUEUE_MAX_MESSAGE_COUNT = 40
        private const val TOAST_DURATION_MILLS = 1500
        private const val CLEAR_BOUNDS_DELAY = 5_000L
    }

    private val handler: Handler by lazy {
        Handler(looper)
    }

    private val context by lazy {
        if (isAppProcess) {
            ContextThemeWrapper(A11yAutomatorService.require(), R.style.AppTheme)
        } else {
            ThemedWindowContext(ContextBridge.getAppResourceContext(), Binder())
        }
    }

    private val windowManager by lazy {
        context.getSystemService(WindowManager::class.java)
    }

    private lateinit var textView: TextView

    /**
     * Best-effort: point the remote process' base context at *our* class loader before
     * inflating, so layout inflation can resolve this app's own view classes.
     *
     * This must never be fatal. The field is an implementation detail of the platform
     * `ContextImpl` and is absent on some releases -- on this project's Android 7.1.2
     * test device it does not exist at all. Probing it used to throw
     * `NoSuchFieldException` straight out of the `lazy` initialiser below, which killed
     * the whole Shizuku (shell) process every time a task drew an overlay toast or
     * accessibility bounds.
     *
     * The authoritative fix lives in [ThemedWindowContext.getClassLoader], which
     * overrides the loader returned to inflaters on every API level. This patch is only
     * an extra safety net for whatever still reads the context's loader directly.
     */
    private fun patchContextClassLoaderIfPossible(context: Context) {
        runCatching {
            // Walk the wrapper chain: the field lives on the ContextImpl, which may be
            // hidden behind one or more ContextWrapper levels depending on the ROM.
            var ctx: Context? = context
            while (ctx != null) {
                val owner = ctx
                val field = runCatching { owner.javaClass.getDeclaredField("mClassLoader") }
                    .getOrNull()
                if (field != null) {
                    field.isAccessible = true
                    field.set(owner, javaClass.classLoader)
                    return@runCatching
                }
                ctx = (owner as? ContextWrapper)?.baseContext
            }
        }.onFailure {
            logcat("OverlayToastBridge: classloader patch skipped - ${it.message}")
        }
    }

    private val container: DrawBoundsFrameLayout by lazy {
        if (isPrivilegedProcess) {
            patchContextClassLoaderIfPossible(context)
        }
        val binding = OverlayToastBinding.inflate(LayoutInflater.from(context))
        textView = binding.tvToast
        binding.root.casted()
    }

    /**
     * A transparent touchable window that exactly covers the current toast, so that tapping
     * the toast dismisses it. The toast window itself must stay untouchable, for the same
     * window is also used to draw accessibility bounds.
     */
    private val touchView: View by lazy {
        View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { dismissCurrentToast() }
        }
    }

    private var isTouchViewAttached = false

    private fun updateToastTouchWindow() {
        handler.post {
            if (!::textView.isInitialized || !textView.isVisible) {
                if (isTouchViewAttached) {
                    try { windowManager.removeView(touchView) } catch (_: Throwable) {}
                    isTouchViewAttached = false
                }
                return@post
            }
            val params = baseLayoutParams.apply {
                width = if (textView.width > 0) textView.width
                else WindowManager.LayoutParams.WRAP_CONTENT
                height = if (textView.height > 0) textView.height
                else WindowManager.LayoutParams.WRAP_CONTENT
                flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            }
            if (isTouchViewAttached) {
                try { windowManager.updateViewLayout(touchView, params) } catch (_: Throwable) {}
            } else {
                isTouchViewAttached = runCatching { windowManager.addView(touchView, params) }
                    .isSuccess
            }
        }
    }

    private fun dismissCurrentToast() {
        if (queue.isEmpty()) return
        handler.removeCallbacksAndMessages(null)
        transitToastToDismiss {
            queue.poll()
            if (queue.isNotEmpty()) showQueued()
        }
    }

    /**
     * Window type for the overlay, in the privileged process.
     *
     * `TYPE_SECURE_SYSTEM_OVERLAY` is hidden and was removed from some platform
     * releases, so resolving it at window-creation time must not be fatal. Fall back to
     * the still-supported `TYPE_SYSTEM_OVERLAY`, then to the public overlay type where
     * the platform offers one.
     */
    private val privilegedOverlayType: Int by lazy {
        listOf("TYPE_SECURE_SYSTEM_OVERLAY", "TYPE_SYSTEM_OVERLAY")
            .firstNotNullOfOrNull { field ->
                runCatching { (WindowManager.LayoutParams::class.java.getField(field)[null] as Int) }
                    .getOrNull()
            } ?: (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            })
    }

    private val baseLayoutParams
        get() = WindowManager.LayoutParams().apply {
            type = if (isAppProcess) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else privilegedOverlayType
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            format = PixelFormat.TRANSLUCENT
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.CENTER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsSides = Side.all()
                fitInsetsTypes = WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout()
            }
        }

    private val queue: Queue<CharSequence?> = ConcurrentLinkedQueue<CharSequence?>()

    private fun transitToastToShow(msg: CharSequence?, onEnd: (Transition) -> Unit) {
        // Running an animation for every queued message causes frame drops when a task
        // fires a lot of toasts, so updates are applied directly once the queue is busy.
        val animate = queue.size <= 1
        if (!animate) {
            if (!::textView.isInitialized) {
                windowManager.addView(container, baseLayoutParams)
            }
            textView.isVisible = true
            textView.text = msg ?: "null".italic()
            updateToastTouchWindow()
            onEnd(MaterialSharedAxis(MaterialSharedAxis.Z, true).apply { duration = 0L })
            return
        }
        val transition = MaterialSharedAxis(MaterialSharedAxis.Z, true)
            .setInterpolator(FastOutSlowInInterpolator())
        transition.doOnEnd(onEnd)
        if (!::textView.isInitialized) {
            windowManager.addView(container, baseLayoutParams)
            container.doOnPreDraw {
                TransitionManager.beginDelayedTransition(container, transition)
                textView.isVisible = true
            }
        } else {
            TransitionManager.beginDelayedTransition(container, transition)
            textView.isVisible = true
        }
        textView.text = msg ?: "null".italic()
        updateToastTouchWindow()
    }

    private inline fun transitToastToDismiss(crossinline onEnd: () -> Unit) {
        if (textView.isVisible) {
            val transition = MaterialSharedAxis(MaterialSharedAxis.Z, false)
            transition.doOnEnd {
                updateToastTouchWindow()
                onEnd()
            }
            TransitionManager.beginDelayedTransition(container, transition)
            textView.isVisible = false
        } else {
            onEnd()
        }
    }

    private fun showQueued() {
        handler.post {
            transitToastToShow(queue.peek()) {
                handler.postDelayed(TOAST_DURATION_MILLS - it.duration) {
                    transitToastToDismiss {
                        queue.poll()
                        if (queue.isNotEmpty()) showQueued()
                    }
                }
            }
        }
    }

    private fun enqueueMessage(msg: CharSequence?) {
        if (queue.size < QUEUE_MAX_MESSAGE_COUNT) {
            queue.offer(msg)
        }
    }

    @Synchronized
    fun showOverlayToast(msg: CharSequence?) {
        if (queue.isEmpty()) {
            enqueueMessage(msg)
            showQueued()
        } else {
            enqueueMessage(msg)
        }
    }

    private val clearBoundsTask = Runnable {
        container.clearBounds()
    }

    fun drawAccessibilityBounds(node: AccessibilityNodeInfo) {
        if (!::textView.isInitialized) {
            handler.post {
                windowManager.addView(container, baseLayoutParams)
                postDrawAccessibilityBounds(node)
            }
        } else {
            postDrawAccessibilityBounds(node)
        }
    }

    private fun postDrawAccessibilityBounds(node: AccessibilityNodeInfo) {
        handler.removeCallbacks(clearBoundsTask)
        container.drawAccessibilityNode(node)
        handler.postDelayed(clearBoundsTask, CLEAR_BOUNDS_DELAY)
    }

    fun clearAccessibilityBounds() {
        clearBoundsTask.run()
    }

    fun destroy() {
        if (isTouchViewAttached) {
            try { windowManager.removeView(touchView) } catch (_: Throwable) {}
            isTouchViewAttached = false
        }
        if (container.isAttachedToWindow) {
            windowManager.removeView(container)
            queue.clear()
            handler.removeCallbacksAndMessages(null)
        }
    }
}