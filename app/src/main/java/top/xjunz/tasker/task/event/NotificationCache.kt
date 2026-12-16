/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.event

/**
 * Caches the most recently received notifications (owner package, first
 * text pane, timestamp), consumed by notification criteria.
 *
 * @author xjunz 2024/11/10
 */
object NotificationCache {

    data class Entry(
        val packageName: String,
        val text: String,
        val receivedAt: Long
    )

    @Volatile
    private var recent: ArrayDeque<Entry> = ArrayDeque()

    const val MAX_ENTRIES = 20

    @Synchronized
    fun onNotificationReceived(packageName: String, text: String) {
        recent.addFirst(Entry(packageName, text, System.currentTimeMillis()))
        while (recent.size > MAX_ENTRIES) {
            recent.removeLast()
        }
    }

    /**
     * Whether the notification from [packageName] (optionally matching
     * [text]) was received within the last [withinMills].
     */
    @Synchronized
    fun exists(packageName: String? = null, text: String? = null, withinMills: Long = 60_000): Boolean {
        val now = System.currentTimeMillis()
        return recent.any {
            it.receivedAt >= now - withinMills &&
                (packageName == null || it.packageName == packageName) &&
                (text == null || it.text.contains(text))
        }
    }

    /**
     * The most recent matching entry, or null.
     */
    @Synchronized
    fun latest(packageName: String? = null): Entry? {
        return recent.firstOrNull {
            packageName == null || it.packageName == packageName
        }
    }

    @Synchronized
    fun clear() {
        recent = ArrayDeque()
    }
}