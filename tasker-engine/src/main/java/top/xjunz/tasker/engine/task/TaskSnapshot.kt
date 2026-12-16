/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.engine.task

import android.os.Parcel
import android.os.Parcelable
import android.util.ArrayMap
import androidx.core.os.ParcelCompat
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.RootFlow
import top.xjunz.tasker.engine.runtime.AppletIndexer

/**
 * Characters of a failure reason kept when it is written to the persisted log or rendered in the
 * UI. A shell action's stderr (or an exception's stack) can be kilobytes long; an untruncated copy
 * would either push the surrounding evidence out of the 4MB trace.log window or blow up the
 * snapshot row, which is the exact failure mode this budget exists to prevent. Long enough to
 * carry a real `svc`/`sh` message plus a little context.
 */
const val MAX_FAILURE_REASON_CHARS = 240

/** Value used when a failure carried neither a value nor an exception. */
const val FAILURE_REASON_NONE = "(no reason reported)"

/**
 * Render a failure reason as ONE short, greppable line.
 *
 * Order of preference matches the UI's: the offending value ([actual]) is what the user can act on
 * ("stderr text", "text=×"), and only a thrown exception ([throwable]) describes an internal
 * error. For a throwable only the class name, the message and the first two frames are kept — a
 * full stack in trace.log would evict everything around it.
 *
 * All whitespace is collapsed because `sh`/`svc` write stderr as several lines; a multi-line
 * payload in trace.log reads like a stack trace and is impossible to grep.
 *
 * @return `null` when there is nothing to report, so callers can distinguish "no reason" from an
 *         empty string.
 */
fun formatFailureReason(
    actual: Any?,
    throwable: Throwable?,
    maxChars: Int = MAX_FAILURE_REASON_CHARS
): String? {
    val raw = when {
        actual != null -> actual.toString()
        throwable != null -> buildString {
            append(throwable::class.java.name)
            throwable.message?.let { append(": ").append(it) }
            throwable.stackTrace.take(2).forEach { append(" @ ").append(it) }
        }

        else -> return null
    }
    return truncateFailureReason(raw, maxChars)
}

/**
 * Flatten and truncate an already-rendered reason (e.g. [TaskSnapshot.Failure.actual] /
 * [TaskSnapshot.Failure.exception], which travel as plain strings over the binder).
 */
fun truncateFailureReason(raw: String?, maxChars: Int = MAX_FAILURE_REASON_CHARS): String? {
    if (raw == null) return null
    val flat = raw.replace(Regex("\\s+"), " ").trim()
    if (flat.isEmpty()) return null
    if (flat.length <= maxChars) return flat
    // Say explicitly that it was cut: a silently shortened stderr invites the reader to trust a
    // fragment as the whole message.
    return flat.take(maxChars) + "…(truncated, ${flat.length} chars total)"
}

/**
 * @author xjunz 2023/01/24
 */
class TaskSnapshot(
    val id: String,
    val checksum: Long,
    var startTimestamp: Long = -1,
    var endTimestamp: Long = -1,
    var isSuccessful: Boolean = false,
    var log: String? = null
) : Parcelable {

    val isRunning get() = endTimestamp == -1L

    val duration: Int get() = (endTimestamp - startTimestamp).toInt()

    var successes: MutableSet<Long> = mutableSetOf()

    var failures: MutableSet<Failure> = mutableSetOf()

    var current: Long = -1

    var currentApplet: Applet? = null

    lateinit var succeededApplets: List<Applet>

    lateinit var failedApplets: Map<Applet, Failure>

    fun loadApplets(root: RootFlow) {
        succeededApplets = successes.map {
            getAppletWithHierarchy(root, it)
        }
        val failed = ArrayMap<Applet, Failure>()
        for (failure in failures) {
            failed[getAppletWithHierarchy(root, failure.hierarchy)] = failure
        }
        failedApplets = failed
        if (current != -1L) {
            currentApplet = getAppletWithHierarchy(root, current)
        }
    }

    fun clearLog() {
        logcatBuffer.clear()
    }

    /**
     * One short line explaining why this snapshot failed, or [FAILURE_REASON_NONE] when the run
     * reported no cause. [failures] preserves insertion order and the observer reports the
     * innermost applet first, so the first entry is the one that actually carries the cause
     * (an outer flow only reports "failed" after its child did).
     */
    fun failureReason(): String = failures.firstOrNull()?.reason ?: FAILURE_REASON_NONE

    private fun getAppletWithHierarchy(root: RootFlow, hierarchy: Long): Applet {
        val parsed = AppletIndexer.parse(hierarchy)
        var applet: Applet = root
        parsed.forEach { i ->
            applet = (applet as Flow)[i]
        }
        return applet
    }

    constructor(parcel: Parcel) : this(
        parcel.readString()!!,
        parcel.readLong(),
        parcel.readLong(),
        parcel.readLong(),
        parcel.readByte() != 0.toByte(),
        parcel.readString()
    ) {
        successes = parcel.createLongArray()!!.toMutableSet()
        failures = ParcelCompat.readParcelableArray(
            parcel,
            Failure::class.java.classLoader,
            Failure::class.java
        )!!.toMutableSet()
        current = parcel.readLong()
    }

    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeString(id)
        parcel.writeLong(checksum)
        parcel.writeLong(startTimestamp)
        parcel.writeLong(endTimestamp)
        parcel.writeByte(if (isSuccessful) 1 else 0)
        parcel.writeString(log)
        parcel.writeLongArray(successes.toLongArray())
        parcel.writeParcelableArray(failures.toTypedArray(), 0)
        parcel.writeLong(current)
    }

    override fun describeContents(): Int {
        return 0
    }

    fun contentEquals(other: TaskSnapshot): Boolean {
        if (this === other) return false
        if (checksum != other.checksum) return false
        if (isSuccessful != other.isSuccessful) return false
        if (isRunning != other.isRunning) return false
        if (!successes.toTypedArray().contentEquals(other.successes.toTypedArray())) return false
        if (!failures.toTypedArray().contentEquals(other.failures.toTypedArray())) return false
        return true
    }

    private val logcatBuffer by lazy {
        StringBuilder()
    }

    fun logcat(log: String?) {
        logcatBuffer.appendLine(log ?: "")
        if (logcatBuffer.length > 128 * 1024) {
            logcatBuffer.deleteRange(0, 128)
        }
    }

    fun closeLog() {
        log = logcatBuffer.toString()
        logcatBuffer.clear()
    }

    companion object CREATOR : Parcelable.Creator<TaskSnapshot> {
        override fun createFromParcel(parcel: Parcel): TaskSnapshot {
            return TaskSnapshot(parcel)
        }

        override fun newArray(size: Int): Array<TaskSnapshot?> {
            return arrayOfNulls(size)
        }
    }

    class Failure(
        val hierarchy: Long,
        val actual: String?,
        val exception: String?
    ) : Parcelable {

        constructor(parcel: Parcel) : this(
            parcel.readLong(),
            parcel.readString(),
            parcel.readString()
        )

        /**
         * One short line describing why the applet failed, safe to put in a list row and in
         * trace.log: [actual] first (the value the user can act on), the exception only as a
         * fallback, both flattened and truncated by [truncateFailureReason].
         *
         * Never null: a row that silently renders nothing is exactly the "I don't know why it
         * failed" complaint, so absence is spelled out by [FAILURE_REASON_NONE].
         */
        val reason: String
            get() = truncateFailureReason(actual)
                ?: exception?.let { truncateFailureReason(it) }
                ?: FAILURE_REASON_NONE

        override fun writeToParcel(parcel: Parcel, flags: Int) {
            parcel.writeLong(hierarchy)
            parcel.writeString(actual)
            parcel.writeString(exception)
        }

        override fun describeContents(): Int {
            return 0
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as Failure

            if (hierarchy != other.hierarchy) return false
            if (actual != other.actual) return false
            if (exception != other.exception) return false

            return true
        }

        override fun hashCode(): Int {
            var result = hierarchy.hashCode()
            result = 31 * result + (actual?.hashCode() ?: 0)
            result = 31 * result + (exception?.hashCode() ?: 0)
            return result
        }

        companion object CREATOR : Parcelable.Creator<Failure> {
            fun fromAppletResult(hierarchy: Long, result: AppletResult): Failure {
                return Failure(
                    hierarchy,
                    result.actual?.toString(),
                    result.throwable?.stackTraceToString()
                )
            }

            override fun createFromParcel(parcel: Parcel): Failure {
                return Failure(parcel)
            }

            override fun newArray(size: Int): Array<Failure?> {
                return arrayOfNulls(size)
            }
        }

    }

}