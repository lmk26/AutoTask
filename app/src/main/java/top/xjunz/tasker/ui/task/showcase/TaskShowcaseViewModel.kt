/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.showcase

import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import top.xjunz.shared.trace.logcatStackTrace
import kotlin.coroutines.resume
import top.xjunz.tasker.R
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.invokeOnError
import top.xjunz.tasker.ktx.require
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ktx.toastUnexpectedError
import top.xjunz.tasker.task.runtime.LocalTaskManager
import top.xjunz.tasker.task.runtime.LocalTaskManager.isEnabled
import top.xjunz.tasker.task.storage.TaskStorage

/**
 * @author xjunz 2022/12/20
 */
class TaskShowcaseViewModel : ViewModel() {

    companion object {
        private const val OVERWRITE = "overwrite"
        private const val SKIP = "skip"
    }

    /**
     * Context used to ask the overwrite question. The view model is owned by the activity, so
     * the application context is used — a dialog tied to a fragment-scoped context would leak or
     * be destroyed underneath us while the coroutine is still suspended.
     */
    private val overwriteDialogContext: android.content.Context get() = top.xjunz.tasker.app

    val requestTrackTask = MutableLiveData<XTask>()

    val requestEditTask = MutableLiveData<Pair<XTask, Flow?>>()

    val requestDeleteTask = MutableLiveData<XTask>()

    val onTaskDeleted = MutableLiveData<XTask>()

    val requestToggleTask = MutableLiveData<XTask>()

    val onTaskToggled = MutableLiveData<XTask>()

    val onTaskUpdated = MutableLiveData<XTask>()

    /**
     * Request adding a new task.
     */
    val requestAddNewTasks = MutableLiveData<List<XTask>>()

    /**
     * When a new task is added.
     */
    val onNewTaskAdded = MutableLiveData<XTask>()

    val onTaskPauseStateChanged = MutableLiveData<Long>()

    fun listenTaskPauseStateChanges() {
        LocalTaskManager.setOnTaskPausedStateChangedListener {
            onTaskPauseStateChanged.postValue(it)
        }
    }

    override fun onCleared() {
        super.onCleared()
        LocalTaskManager.setOnTaskPausedStateChangedListener(null)
    }

    fun deleteRequestedTask() {
        val task = requestDeleteTask.require()
        runCatching {
            TaskStorage.removeTask(task)
            LocalTaskManager.removeTask(task)
            onTaskDeleted.value = task
            toast(R.string.format_task_removed.format(task.metadata.title))
        }.onFailure {
            toastUnexpectedError(it)
        }
    }

    /**
     * Add the tasks in [requestAddNewTasks].
     *
     * When some of them already exist (same checksum), the user is asked whether to overwrite
     * instead of silently skipping. Answering "overwrite" replaces both the stored file and the
     * in-memory entry, so the imported content wins but the task stays a single task.
     */
    fun addRequestedTasks() {
        viewModelScope.async {
            val tasks = requestAddNewTasks.require()
            val duplicated = mutableListOf<XTask>()
            val succeeded = mutableListOf<XTask>()
            val fresh = mutableListOf<XTask>()
            tasks.forEach {
                if (TaskStorage.getAllTasks().contains(it)) {
                    duplicated.add(it)
                } else {
                    fresh.add(it)
                }
            }
            fresh.forEach {
                TaskStorage.persistTask(it)
                TaskStorage.addTask(it)
                onNewTaskAdded.value = it
                succeeded.add(it)
            }
            when {
                duplicated.isEmpty() -> {
                    if (succeeded.isNotEmpty()) {
                        toast(R.string.format_import_tasks_succeeded.format(succeeded.size))
                    }
                }

                else -> awaitOverwriteChoice(
                    duplicated, succeeded, onOverwrite = { incoming ->
                        // `persistTask` is a suspend function and `onOverwrite` is called from a
                        // non-suspending callback, so each replacement gets its own coroutine.
                        incoming.forEach { task ->
                            viewModelScope.launch {
                                val existing = TaskStorage.getAllTasks().firstOrNull {
                                    it.checksum == task.checksum
                                }
                                runCatching {
                                    if (existing != null) {
                                        // Remove the old file first (it is keyed by checksum),
                                        // then persist the incoming body under the same key.
                                        TaskStorage.removeTask(existing)
                                    }
                                    TaskStorage.persistTask(task)
                                    TaskStorage.addTask(task)
                                    onNewTaskAdded.value = task
                                    succeeded.add(task)
                                }.onFailure {
                                    it.logcatStackTrace()
                                    toastUnexpectedError(it)
                                }
                            }
                        }
                    }
                )
            }
        }.invokeOnError {
            it.logcatStackTrace()
            toastUnexpectedError(it)
        }
    }

    /**
     * Ask the user what to do about [duplicated] tasks.
     *
     * Falls back to skipping (the old behaviour) when there is no context to show a dialog from,
     * which can happen if the view model outlives its fragment.
     */
    private suspend fun awaitOverwriteChoice(
        duplicated: MutableList<XTask>,
        succeeded: MutableList<XTask>,
        onOverwrite: (List<XTask>) -> Unit,
    ) {
        val answer = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<String?> { cont ->
                val ctx = overwriteDialogContext
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.format_tasks_already_exist)
                    .setMessage(
                        ctx.getString(
                            R.string.tip_task_overwrite_or_skip, duplicated.size
                        )
                    )
                    .setPositiveButton(R.string.overwrite) { _, _ -> cont.resume(OVERWRITE) }
                    .setNegativeButton(R.string.skip) { _, _ -> cont.resume(SKIP) }
                    .setOnCancelListener { cont.resume(null) }
                    .show()
            }
        }
        when (answer) {
            OVERWRITE -> {
                onOverwrite(duplicated)
                toast(R.string.format_import_tasks_overwritten.format(duplicated.size))
            }

            SKIP -> reportSkipped(duplicated, succeeded)
            else -> reportSkipped(duplicated, succeeded)
        }
    }

    private fun reportSkipped(duplicated: List<XTask>, succeeded: List<XTask>) {
        if (duplicated.size == 1 && succeeded.isEmpty()) {
            toast(R.string.prompt_repeated_task)
        } else if (duplicated.isEmpty()) {
            toast(R.string.format_import_tasks_succeeded.format(succeeded.size))
        } else {
            toast(R.string.format_import_tasks_failed.format(duplicated.size, succeeded.size))
        }
    }

    fun updateTask(prevChecksum: Long, task: XTask) {
        viewModelScope.launch {
            val currentChecksum = task.checksum
            var removed = false
            // Assign to old checksum temporarily to remove the old file
            task.metadata.checksum = prevChecksum
            try {
                TaskStorage.removeTask(task)
                removed = true
            } catch (t: Throwable) {
                t.logcatStackTrace()
                toastUnexpectedError(t)
            }
            // Restore checksum to current one
            task.metadata.checksum = currentChecksum
            if (!removed) return@launch
            try {
                TaskStorage.persistTask(task)
                TaskStorage.addTask(task)
                LocalTaskManager.updateTask(prevChecksum, task)
                toast(R.string.task_updated)
                onTaskUpdated.value = task
            } catch (t: Throwable) {
                onTaskDeleted.value = task
                toastUnexpectedError(t)
            }
        }
    }

    fun toggleTask(task: XTask) {
        if (task.isEnabled) {
            LocalTaskManager.removeTask(task)
        } else {
            LocalTaskManager.enableResidentTask(task)
        }
        TaskStorage.toggleTaskFilename(task)
        onTaskToggled.value = task
    }
}
