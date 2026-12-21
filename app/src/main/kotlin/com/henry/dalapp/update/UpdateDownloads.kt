package com.henry.dalapp.update

import android.app.Application
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import com.henry.dalapp.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

/** One user-selected APK. Android owns the bytes and retries; the ticket restores the dialog offline. */
internal class UpdateDownloads(private val app: Application, private val state: MutableStateFlow<UpdateInstallState>) {
    @Serializable
    private data class Ticket(val id: Long, val release: UpdateInfo, val name: String)

    private companion object {
        const val READ_ERROR = "无法读取系统下载任务，请检查下载管理器后重试"
    }

    private val lock = Mutex()
    private val manager get() = checkNotNull(app.getSystemService(DownloadManager::class.java))
    private val preferences by lazy { app.getSharedPreferences("apk_transfer", Context.MODE_PRIVATE) }
    private var active: Ticket? = null

    private fun forget(ticket: Ticket) {
        manager.remove(ticket.id)
        check(preferences.edit().remove("ticket").commit())
        active = null
    }

    fun restore(): Pair<UpdateInfo, UpdateInstallState>? {
        val row = preferences.getString("ticket", null) ?: return null
        val ticket = try { Json.decodeFromString<Ticket>(row) } catch (e: IllegalArgumentException) {
            android.util.Log.w("Dalapp", "Invalid update ticket", e)
            preferences.edit().remove("ticket").apply()
            return null
        }
        active = ticket
        return try {
            if (SemVersion(ticket.release.version) <= SemVersion(BuildConfig.VERSION_NAME)) {
                forget(ticket)
                null
            } else ticket.release to query(ticket)
        } catch (e: Exception) {
            android.util.Log.w("Dalapp", "Cannot restore system download", e)
            ticket.release to UpdateInstallState.Failed(READ_ERROR)
        }
    }

    // Enter the mutex before dispatching IO: an immediate cancel must follow enqueue, never overtake it.
    private suspend fun change(failure: String, action: () -> UpdateInstallState?) {
        lock.withLock {
            try {
                withContext(Dispatchers.IO) { action()?.let { state.value = it } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("Dalapp", "System download operation failed", e)
                state.value = UpdateInstallState.Failed(failure)
            }
        }
    }

    suspend fun start(release: UpdateInfo, asset: UpdateDownload) =
        change("无法开始下载，请检查系统下载管理器和可用空间") {
            active?.let(::forget)
            val request = DownloadManager.Request(Uri.parse(asset.url))
                .setTitle(asset.name)
                .setDescription("Dalapp v${release.version}")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            val ticket = Ticket(manager.enqueue(request), release, asset.name)
            active = ticket
            if (!preferences.edit().putString("ticket", Json.encodeToString(ticket)).commit()) {
                forget(ticket)
                throw IOException("Cannot persist download ticket")
            }
            UpdateInstallState.Downloading(asset.name, null)
        }

    suspend fun refresh() =
        change(READ_ERROR) { active?.let(::query) }

    suspend fun cancel() =
        change("未能确认取消下载，请检查系统下载管理器") {
            active?.let(::forget)
            UpdateInstallState.Idle
        }

    private fun query(ticket: Ticket): UpdateInstallState {
        val cursor = manager.query(DownloadManager.Query().setFilterById(ticket.id))
            ?: throw IOException("Download manager unavailable")
        val result = cursor.use {
            fun number(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
            if (!cursor.moveToFirst()) return@use UpdateInstallState.Failed("下载任务已移除，请重新下载")
            when (val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uri = manager.getUriForDownloadedFile(ticket.id)
                    if (uri == null || number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR) <= 0L)
                        UpdateInstallState.Failed("安装包不可用，请重新下载")
                    else UpdateInstallState.ReadyToInstall(uri, ticket.name)
                }
                DownloadManager.STATUS_FAILED -> UpdateInstallState.Failed(
                    when (number(DownloadManager.COLUMN_REASON).toInt()) {
                        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "存储空间不足，请腾出空间后重试"
                        else -> "下载失败，请检查网络后重试"
                    },
                )
                else -> UpdateInstallState.Downloading(ticket.name,
                    downloadFraction(number(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                        number(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
                    waiting = status == DownloadManager.STATUS_PAUSED)
            }
        }
        if (result is UpdateInstallState.Failed) forget(ticket)
        return result
    }
}

internal fun downloadFraction(received: Long, total: Long): Float? =
    if (total <= 0L || received < 0L) null else (received.toDouble() / total).coerceIn(0.0, 1.0).toFloat()
