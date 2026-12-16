/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */
package top.xjunz.tasker.bridge

import android.content.Context
import android.os.Binder
import android.view.WindowManagerImpl
import androidx.appcompat.view.ContextThemeWrapper
import top.xjunz.tasker.R
import top.xjunz.tasker.annotation.Privileged

@Privileged
class ThemedWindowContext(context: Context, private val binder: Binder) :
    ContextThemeWrapper(context, R.style.AppTheme) {

    /**
     * Everything inflated through this context (overlay toast, node bounds) references
     * this app's own classes -- `DrawBoundsFrameLayout` and the generated binding.
     *
     * In the Shizuku (shell) process the wrapped base context is a `ContextImpl` whose
     * loader is the system one, so resolving a custom tag name there fails with
     * `ClassNotFoundException`. Returning this class' loader makes inflation independent
     * of that, on every API level, with no reflection.
     */
    override fun getClassLoader(): ClassLoader {
        return ThemedWindowContext::class.java.classLoader ?: super.getClassLoader()
    }

    override fun getSystemService(name: String): Any {
        if (Context.WINDOW_SERVICE != name) {
            return super.getSystemService(name)
        }
        val impl = super.getSystemService(name) as WindowManagerImpl
        impl.setDefaultToken(binder)
        return impl
    }
}