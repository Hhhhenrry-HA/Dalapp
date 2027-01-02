package com.henry.dalapp

import com.henry.dalapp.contract.resident.*

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.henry.dalapp.mobile.AndroidResident
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** The system gets only a wake time. Rust owns pending work and claims it
 * in the same loop used by an already running application. */
class MaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val resident = (applicationContext as DalappApplication).resident
        return try {
            while (resident.read { command(Command.MaintenanceWake).jsonPrimitive.boolean }) delay(1000)
            rearm(applicationContext, resident, id)
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.retry() }
    }

    companion object {
        private const val NAME = "dalapp.maintenance"
        private val scheduling = Mutex()

        internal suspend fun rearm(context: Context, resident: AndroidResident, current: UUID? = null) {
            val due = resident.read { command(Command.MaintenanceDue).jsonPrimitive.longOrNull } ?: return
            schedule(context, due, current)
        }

        private suspend fun schedule(context: Context, due: Long, current: UUID?) = withContext(Dispatchers.IO) {
            scheduling.withLock {
                val manager = WorkManager.getInstance(context)
                val pending = manager.getWorkInfosForUniqueWork(NAME).get()
                    .filterNot { it.state.isFinished || it.id == current }
                // Do not postpone an earlier alarm or cancel a worker already
                // holding the application alive. It will rearm from Rust.
                if (pending.any { it.state == WorkInfo.State.RUNNING || it.nextScheduleTimeMillis <= due }) return@withLock
                val request = OneTimeWorkRequestBuilder<MaintenanceWorker>()
                    .setInitialDelay((due - System.currentTimeMillis()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                    .build()
                val policy = if (current == null) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE
                manager.enqueueUniqueWork(NAME, policy, request).result.get()
                Unit
            }
        }
    }
}
