package com.henry.dalapp

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.henry.dalapp.session.GenerationHost
import com.henry.dalapp.session.GenerationProgress
import com.henry.dalapp.session.GenerationUnavailable
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job

/** Process-local registry, confined to Main together with the Android service lifecycle. */
internal class GenerationServiceHost(context: Context) : GenerationHost {
    private val app = context.applicationContext
    private val operations = linkedMapOf<String, Work>()
    private var startTicket: String? = null
    private var service: GenerationService? = null

    init { GenerationService.clearOperationNotices(app) }

    internal class Work(var progress: GenerationProgress, val job: Job, val requestStop: (() -> Unit)?) {
        val id: String = UUID.randomUUID().toString()
        val ready = CompletableDeferred<Unit>()
    }

    val pendingStart get() = startTicket
    fun activeWork(): List<Work> = operations.values.toList()
    fun attachedTo(instance: GenerationService): Boolean = service === instance

    override suspend fun <T> run(progress: GenerationProgress, requestStop: (() -> Unit)?, block: suspend () -> T): T {
        var registered: Work? = null
        try {
            return coroutineScope {
                currentCoroutineContext().ensureActive()
                check(operations.values.none { it.progress.conversationId == progress.conversationId }) {
                    "A foreground operation already owns this conversation"
                }
                val work = Work(progress, currentCoroutineContext().job, requestStop)
                registered = work
                operations[work.id] = work
                val attached = service
                if (attached != null) {
                    attached.operationsChanged()
                    work.ready.complete(Unit)
                } else if (startTicket == null) {
                    startTicket = work.id
                    try {
                        ContextCompat.startForegroundService(app, Intent(app, GenerationService::class.java)
                            .putExtra(GenerationService.WORK_ID, work.id))
                    } catch (e: RuntimeException) {
                        rejectStart(work.id, e)
                    }
                }
                // Nothing writes a question or requests a model before foreground promotion.
                work.ready.await()
                block()
            }
        } finally {
            registered?.let { work ->
                if (operations.remove(work.id) != null) {
                    if (operations.isEmpty()) startTicket = null
                    service?.operationsChanged()
                }
            }
        }
    }

    override fun update(progress: GenerationProgress) {
        val work = operations.values.find { it.progress.conversationId == progress.conversationId } ?: return
        if (work.progress == progress) return
        work.progress = progress
        service?.operationsChanged()
    }

    fun attach(instance: GenerationService, ticket: String) {
        if (ticket != startTicket) return
        startTicket = null
        service = instance
        instance.operationsChanged()
        for (work in activeWork()) work.ready.complete(Unit)
    }

    fun rejectStart(ticket: String, cause: RuntimeException) {
        if (ticket != startTicket) return
        startTicket = null
        val pending = activeWork()
        operations.clear()
        for (work in pending) work.ready.completeExceptionally(GenerationUnavailable(cause))
    }

    fun cancel(instance: GenerationService, operationId: String?) {
        if (operationId != null && attachedTo(instance)) {
            val work = operations[operationId] ?: return
            if (work.requestStop != null) work.requestStop.invoke()
            else work.job.cancel(com.henry.dalapp.session.GenerationStopped())
        }
    }

    fun detach(instance: GenerationService, reason: String) {
        if (!attachedTo(instance)) return
        service = null
        val work = activeWork()
        operations.clear()
        for (operation in work) operation.job.cancel(CancellationException(reason))
    }
}
