package com.henry.dalapp.update

import android.app.Application
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.henry.dalapp.BuildConfig
import com.henry.dalapp.network.NetworkRoute
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One user-selected APK; the ticket restores the dialog and completed package after process death. */
internal class UpdateDownloads(private val app: Application, private val state: MutableStateFlow<UpdateInstallState>) {
    @Serializable
    private data class Ticket(val id: Long?, val release: UpdateInfo, val name: String, val localId: String? = null)

    private class RoutedTransfer(val call: Call) {
        @Volatile var progress: Float? = null
    }

    private companion object {
        const val READ_ERROR = "无法读取系统下载任务，请检查下载管理器后重试"
        const val ROUTED_DOWNLOAD_ERROR = "下载失败，请检查网络和可用空间后重试"
    }

    private val lock = Mutex()
    private val manager get() = checkNotNull(app.getSystemService(DownloadManager::class.java))
    private val preferences by lazy { app.getSharedPreferences("apk_transfer", Context.MODE_PRIVATE) }
    private val stagingDirectory get() = File(app.filesDir, "update-staging")
    private val apkDirectory get() = File(app.filesDir, "update-apks")
    private val transferScope = CoroutineScope(Dispatchers.IO)
    private var active: Ticket? = null
    private var routed: RoutedTransfer? = null

    private fun apkFile(ticket: Ticket) = File(apkDirectory, "${UUID.fromString(requireNotNull(ticket.localId))}.apk")

    private fun forget(ticket: Ticket) {
        val id = ticket.id
        if (id != null) {
            manager.remove(id)
        } else {
            routed?.call?.cancel()
            routed = null
            val file = apkFile(ticket)
            if (file.exists() && !file.delete()) throw IOException("Cannot remove update APK")
        }
        check(preferences.edit().remove("ticket").commit())
        active = null
    }

    fun restore(): Pair<UpdateInfo, UpdateInstallState>? {
        // A routed transfer cannot still be running in a newly started process.
        stagingDirectory.listFiles()?.forEach(::deleteStaged)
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
            android.util.Log.w("Dalapp", "Cannot restore update download", e)
            ticket.release to UpdateInstallState.Failed(if (ticket.id == null) ROUTED_DOWNLOAD_ERROR else READ_ERROR)
        }
    }

    // Enter the mutex before dispatching IO: an immediate cancel must follow enqueue, never overtake it.
    private suspend fun change(failure: String, routedFailure: String = failure, action: () -> UpdateInstallState?) {
        lock.withLock {
            val message = if (active?.let { it.id == null } == true) routedFailure else failure
            try {
                withContext(Dispatchers.IO) { action()?.let { state.value = it } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                android.util.Log.w("Dalapp", "Update download operation failed", e)
                state.value = UpdateInstallState.Failed(message)
            }
        }
    }

    suspend fun start(release: UpdateInfo, asset: UpdateDownload) {
        val useRoute = NetworkRoute.enabled
        val failure = if (useRoute) ROUTED_DOWNLOAD_ERROR else "无法开始下载，请检查系统下载管理器和可用空间"
        change(failure) {
            active?.let(::forget)
            if (useRoute) startRouted(release, asset) else startSystem(release, asset)
            UpdateInstallState.Downloading(asset.name, null)
        }
    }

    private fun startSystem(release: UpdateInfo, asset: UpdateDownload) {
        val request = DownloadManager.Request(Uri.parse(asset.url))
            .setTitle(asset.name)
            .setDescription("Dalapp v${release.version}")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
        save(Ticket(manager.enqueue(request), release, asset.name))
    }

    private fun save(ticket: Ticket) {
        active = ticket
        if (!preferences.edit().putString("ticket", Json.encodeToString(ticket)).commit()) {
            forget(ticket)
            throw IOException("Cannot persist download ticket")
        }
    }

    private fun startRouted(release: UpdateInfo, asset: UpdateDownload) {
        val url = asset.url.toHttpUrl()
        require(url.isHttps) { "APK download requires HTTPS" }
        val call = NetworkRoute.httpBuilder()
            .followSslRedirects(false)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
            .newCall(Request.Builder().url(url).build())
        val ticket = Ticket(null, release, asset.name, UUID.randomUUID().toString())
        save(ticket)
        val transfer = RoutedTransfer(call)
        routed = transfer
        transferScope.launch { downloadRouted(ticket, transfer) }
    }

    private suspend fun downloadRouted(ticket: Ticket, transfer: RoutedTransfer) {
        val apk = apkFile(ticket)
        val part = File(stagingDirectory, "${apk.name}.part")
        try {
            val complete = try {
                stagingDirectory.mkdirs()
                transfer.call.execute().use { response ->
                    if (response.code != 200) throw IOException("Download HTTP ${response.code}")
                    val total = response.body.contentLength()
                    val input = response.body.byteStream()
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var received = 0L
                    part.outputStream().use { output ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            received += read
                            transfer.progress = downloadFraction(received, total)
                        }
                    }
                    if (received == 0L || (total >= 0L && received != total)) throw IOException("Incomplete update APK")
                }
                true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!transfer.call.isCanceled()) android.util.Log.w("Dalapp", "Routed update download failed", e)
                false
            }
            change(ROUTED_DOWNLOAD_ERROR) {
                if (routed !== transfer) return@change null
                routed = null
                if (complete) {
                    apkDirectory.mkdirs()
                    if (part.renameTo(apk)) return@change query(ticket)
                    android.util.Log.w("Dalapp", "Cannot publish completed update APK")
                }
                forget(ticket)
                UpdateInstallState.Failed(ROUTED_DOWNLOAD_ERROR)
            }
        } finally {
            deleteStaged(part)
        }
    }

    private fun deleteStaged(file: File) {
        if (file.exists() && !file.delete()) android.util.Log.w("Dalapp", "Cannot remove partial update APK")
    }

    suspend fun refresh() =
        change(READ_ERROR, ROUTED_DOWNLOAD_ERROR) { active?.let(::query) }

    suspend fun cancel() =
        change("未能确认取消下载，请检查系统下载管理器", "未能确认取消下载") {
            active?.let(::forget)
            UpdateInstallState.Idle
        }

    private fun query(ticket: Ticket): UpdateInstallState {
        val result = if (ticket.id == null) queryRouted(ticket) else querySystem(ticket, ticket.id)
        if (result is UpdateInstallState.Failed) forget(ticket)
        return result
    }

    private fun queryRouted(ticket: Ticket): UpdateInstallState {
        routed?.let { return UpdateInstallState.Downloading(ticket.name, it.progress) }
        val apk = apkFile(ticket)
        if (apk.length() <= 0L) return UpdateInstallState.Failed("下载已中断或安装包不可用，请重新下载")
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", apk)
        return UpdateInstallState.ReadyToInstall(uri, ticket.name)
    }

    private fun querySystem(ticket: Ticket, id: Long): UpdateInstallState {
        val cursor = manager.query(DownloadManager.Query().setFilterById(id))
            ?: throw IOException("Download manager unavailable")
        return cursor.use {
            fun number(column: String) = cursor.getLong(cursor.getColumnIndexOrThrow(column))
            if (!cursor.moveToFirst()) return@use UpdateInstallState.Failed("下载任务已移除，请重新下载")
            when (val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uri = manager.getUriForDownloadedFile(id)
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
    }
}

internal fun downloadFraction(received: Long, total: Long): Float? =
    if (total <= 0L || received < 0L) null else (received.toDouble() / total).coerceIn(0.0, 1.0).toFloat()
