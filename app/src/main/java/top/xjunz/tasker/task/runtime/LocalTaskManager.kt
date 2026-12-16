/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.runtime

import android.os.IBinder.DeathRecipient
import top.xjunz.tasker.engine.dto.toDTO
import top.xjunz.tasker.engine.task.TaskManager
import top.xjunz.tasker.engine.task.TaskSnapshot
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.whenAlive

/**
 * @author xjunz 2022/12/17
 */
object LocalTaskManager : TaskManager<XTask, XTask>() {

    var isInitialized = false

    private var peer: IRemoteTaskManager? = null

    private val peerDeathRecipient: DeathRecipient by lazy {
        DeathRecipient {
            peer?.asBinder()?.unlinkToDeath(peerDeathRecipient, 0)
            peer = null
        }
    }

    val XTask.isEnabled: Boolean get() = isResident && tasks.contains(this)

    fun setRemotePeer(peer: IRemoteTaskManager) {
        this.peer?.asBinder()?.linkToDeath(peerDeathRecipient, 0)
        this.peer = peer
        peer.asBinder().linkToDeath(peerDeathRecipient, 0)
    }

    override fun removeTask(identifier: XTask) {
        super.removeTask(identifier)
        peer?.whenAlive {
            // The privileged peer may be out of sync (e.g. after reinstall)
            // and throw on duplicate/invalid transitions; never crash the UI.
            runCatching { it.removeTask(identifier.checksum) }
        }
    }

    override fun enableResidentTask(carrier: XTask) {
        super.enableResidentTask(carrier)
        peer?.whenAlive {
            runCatching { it.enableResidentTask(carrier.toDTO()) }
        }
    }

    override fun addOneshotTaskIfAbsent(carrier: XTask) {
        super.addOneshotTaskIfAbsent(carrier)
        peer?.whenAlive {
            runCatching { it.addOneshotTaskIfAbsent(carrier.toDTO()) }
        }
    }

    override fun updateTask(previousChecksum: Long, updated: XTask) {
        super.updateTask(previousChecksum, updated)
        peer?.whenAlive {
            runCatching { it.updateTask(previousChecksum, updated.toDTO()) }
        }
    }

    override fun getSnapshotCount(id: XTask): Int {
        val remote = peer
        if (remote != null) {
            return runCatching { remote.getSnapshotCount(id.checksum) }
                .getOrElse { super.getSnapshotCount(id) }
        }
        return super.getSnapshotCount(id)
    }

    override fun getAllSnapshots(id: XTask): Array<TaskSnapshot> {
        val remote = peer
        if (remote != null) {
            return runCatching { remote.getAllSnapshots(id.checksum) }
                .getOrElse { super.getAllSnapshots(id) }
        }
        return super.getAllSnapshots(id)
    }

    override fun clearSnapshots(id: XTask) {
        super.clearSnapshots(id)
        peer?.whenAlive {
            runCatching { it.clearSnapshots(id.checksum) }
        }
    }

    override fun asTask(carrier: XTask): XTask {
        return carrier
    }

    override fun List<XTask>.indexOfTask(identifier: XTask): Int {
        return indexOf(identifier)
    }

    override fun clearLog(checksum: Long, snapshotId: String) {
        super.clearLog(checksum, snapshotId)
        peer?.whenAlive {
            runCatching { it.clearLog(checksum, snapshotId) }
        }
    }

    override fun setOnTaskPausedStateChangedListener(listener: XTask.OnTaskPausedStateChangedListener?) {
        super.setOnTaskPausedStateChangedListener(listener)
        peer?.whenAlive {
            runCatching {
                it.setOnTaskPausedListener(
                    if (listener == null) null
                    else object : IOnTaskPauseStateListener.Stub() {
                        override fun onTaskPauseStateChanged(checksum: Long) {
                            listener.onTaskPauseStateChanged(checksum)
                        }
                    }
                )
            }
        }
    }

    override fun getTaskPauseInfo(identifier: XTask): LongArray {
        val remote = peer
        if (remote != null) {
            return runCatching { remote.getTaskPauseInfo(identifier.checksum) }
                .getOrElse { super.getTaskPauseInfo(identifier) }
        }
        return super.getTaskPauseInfo(identifier)
    }

    override val XTask.identifier: XTask get() = this

}