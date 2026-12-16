/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

import android.util.ArrayMap
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.logcatStackTrace
import top.xjunz.tasker.engine.task.EventDispatcher

/**
 * @author xjunz 2023/03/12
 */
class MetaEventDispatcher : EventDispatcher() {

    private val allDispatchers = ArrayMap<Class<*>, EventDispatcher>()

    fun registerEventDispatcher(eventDispatcher: EventDispatcher) {
        allDispatchers[eventDispatcher::class.java] = eventDispatcher
        try {
            eventDispatcher.onRegistered()
        } catch (t: Throwable) {
            t.logcatStackTrace()
        }
    }

    fun <T> getEventDispatcher(clz: Class<T>): T {
        return allDispatchers.getValue(clz).casted()
    }

    override fun addCallback(callback: Callback) {
        // Register on this dispatcher as well as every child so that
        // synthetic events dispatched directly on the meta dispatcher
        // (e.g. EVENT_ON_MANUAL_TRIGGER from the app-process foreground
        // service) still reach resident/oneshot task schedulers.
        super.addCallback(callback)
        allDispatchers.values.forEach {
            it.addCallback(callback)
        }
    }

    override fun removeCallback(callback: Callback) {
        super.removeCallback(callback)
        allDispatchers.values.forEach {
            it.removeCallback(callback)
        }
    }

    override fun destroy() {
        allDispatchers.values.forEach {
            it.destroy()
        }
    }

    override fun onRegistered() {
        // no-op
    }
}