package com.henry.dalapp.tasks

enum class RunStatus { RUNNING, APPROVAL, CONTINUING, SUCCEEDED, QUIET, FAILED, INTERRUPTED, STOPPED;
    val executing get() = this == RUNNING || this == APPROVAL
    val active get() = executing || this == CONTINUING
}

/** A null baseline preserves the last confirmed observation. An empty one re-arms the condition. */
data class TaskResult(val status: RunStatus, val detail: String, val baseline: String? = null) {
    fun shouldNotify(notice: TaskNotice): Boolean = when (status) {
        RunStatus.SUCCEEDED -> notice == TaskNotice.ALL
        RunStatus.INTERRUPTED, RunStatus.FAILED -> notice != TaskNotice.NONE
        else -> false
    }

    companion object {
        fun failure(message: String) = TaskResult(RunStatus.FAILED, message)

        fun check(previous: String?, event: String?, detail: String): TaskResult {
            require(event == null || event.isNotBlank())
            val changed = event != null && event != previous
            return TaskResult(if (changed) RunStatus.SUCCEEDED else RunStatus.QUIET, detail, event.orEmpty())
        }

        fun release(previous: String?, tag: String): TaskResult {
            require(tag.isNotBlank() && tag.length <= 256)
            return if (previous == null) TaskResult(RunStatus.QUIET, "已记住当前版本：$tag", tag)
            else check(previous, tag, if (tag == previous) "当前版本：$tag" else "新版本：$tag（之前是 $previous）")
        }
    }
}
