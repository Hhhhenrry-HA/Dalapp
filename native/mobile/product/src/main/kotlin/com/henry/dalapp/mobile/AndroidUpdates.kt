package com.henry.dalapp.mobile

import com.henry.dalapp.DalappApplication
import com.henry.dalapp.contract.resident.WireNetworkAction
import com.henry.dalapp.contract.resident.WireNetworkRequest
import com.henry.dalapp.contract.resident.WireReleaseOffer
import com.henry.dalapp.contract.resident.WireReleaseRoute
import com.henry.dalapp.contract.resident.WireReleaseSelection
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.henry.dalapp.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.*
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class UpdateStatus(
    val offer: WireReleaseOffer? = null, val checking: Boolean = false, val loading: Boolean = false,
    val percent: Int? = null, val ready: Boolean = false, val notice: Boolean = false,
    val issue: Int? = null, val http: Int? = null, val current: Boolean = false,
)

@Suppress("DEPRECATION")
internal class AndroidUpdates(private val app: DalappApplication) {
    private val pm = app.packageManager
    private val installed = pm.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES)
    val enabled = app.packageName == "com.henry.dalapp" &&
        pm.checkPermission(android.Manifest.permission.INTERNET, app.packageName) == PackageManager.PERMISSION_GRANTED
    private val transport by lazy {
        AndroidHttp(OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).build(), app)
    }
    private suspend fun <T> routed(action: suspend (OkHttpClient) -> T): T {
        val route = WireReleaseRoute.read(app.resident.network(WireNetworkRequest(0uL, false, WireNetworkAction.ReleaseRoute)))
        return transport.releaseClient(route.route, action)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs by lazy { app.getSharedPreferences("release-notice", 0) }
    private val folder get() = File(app.filesDir, "update-apks")
    private val staged get() = File(folder, "available.apk")
    private val partial get() = File(folder, "downloading.apk")
    private var active: Job? = null
    // A cancelled download still owns its call and temporary file until cleanup completes.
    private val busy get() = active?.isCompleted == false
    @Volatile private var downloadCall: Call? = null
    val state = MutableStateFlow(UpdateStatus())
    private var last = 0L

    private fun resolve(location: String, baseline: String? = null) = try {
        WireReleaseSelection.read(Json.parseToJsonElement(NativeBinding.releaseInfo(
            (baseline ?: checkNotNull(installed.versionName)).encodeToByteArray(), location.encodeToByteArray()
        ).decodeToString()))
    } catch (invalid: IllegalStateException) {
        throw IOException(invalid)
    }

    private fun offer(location: String, baseline: String? = null): WireReleaseOffer? = when (val result = resolve(location, baseline)) {
        is WireReleaseSelection.Available -> result.offer
        WireReleaseSelection.Current -> null
        is WireReleaseSelection.Sources -> throw IOException()
    }

    private class Status(val status: Int) : IOException()
    private class InvalidPackage : IOException()
    private fun request(url: String) = Request.Builder().url(url).header("Cache-Control", "no-cache")
        .header("User-Agent", "Dalapp-Android/" + installed.versionName).build()

    private fun latest(client: OkHttpClient, baseline: String?): WireReleaseOffer? {
        val sources = resolve("") as? WireReleaseSelection.Sources ?: throw IOException()
        try {
            client.newBuilder().followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build()
                .newCall(request(sources.latest)).execute().use {
                    if (!it.isRedirect) throw Status(it.code)
                    val location = it.request.url.resolve(it.header("Location") ?: throw IOException())
                        ?: throw IOException()
                    return offer(location.toString(), baseline)
                }
        } catch (_: IOException) {
            client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
                .newCall(request(sources.api)).execute().use {
                if (!it.isSuccessful) throw Status(it.code)
                return offer(Json.parseToJsonElement(it.body.string()).jsonObject.getValue("tag_name").jsonPrimitive.content, baseline)
            }
        }
    }

    private fun verified(file: File, version: String? = null): PackageInfo? {
        if (!file.isFile) return null
        val info = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES) ?: return null
        val expected = installed.signatures?.toSet()?.takeIf { it.isNotEmpty() } ?: return null
        return info.takeIf {
            it.packageName == app.packageName && (version == null || it.versionName == version) &&
                PackageInfoCompat.getLongVersionCode(it) > PackageInfoCompat.getLongVersionCode(installed) &&
                it.signatures?.toSet() == expected
        }
    }

    fun check(automatic: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!enabled || busy || automatic && now - last in 0L until 6 * 3600_000L) return
        state.value = state.value.copy(checking = true, issue = null, http = null, current = false)
        active = scope.launch {
            var saved: WireReleaseOffer? = null
            try {
                saved = withContext(Dispatchers.IO) {
                    val tmp = partial
                    if (tmp.exists() && !tmp.delete()) throw IOException()
                    val local = verified(staged)?.versionName?.let { offer("v$it") }
                    if (staged.exists() && local == null && !staged.delete()) throw IOException()
                    local
                }
                // Local installation remains available without a default network.
                // A skipped automatic check must not consume the next foreground check.
                val networks = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
                val capabilities = networks.activeNetwork?.let(networks::getNetworkCapabilities)
                if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
                    state.value = UpdateStatus(offer = saved, ready = saved != null,
                        issue = if (automatic) null else R.string.apk_check_offline)
                    return@launch
                }
                last = now
                val baseline = saved?.version
                val newer = withContext(Dispatchers.IO) { routed { latest(it, baseline) } }
                val ready = newer == null && saved != null
                val release = newer ?: saved
                val version = release?.version
                val show = automatic && version != null && version != prefs.getString("shown", null)
                state.value = UpdateStatus(offer = release, ready = ready,
                    current = version == null, notice = show)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                state.value = UpdateStatus(offer = saved, ready = saved != null, issue = R.string.apk_check_failed,
                    http = (e as? Status)?.status)
            }
        }
    }

    fun dismiss() {
        state.value.offer?.let { prefs.edit().putString("shown", it.version).apply() }
        state.value = state.value.copy(notice = false)
    }

    fun cancel() {
        if (!state.value.loading) return
        active?.cancel()
        downloadCall?.cancel()
    }

    fun remove() {
        if (!state.value.ready || busy) return
        active = scope.launch {
            val removed = withContext(Dispatchers.IO) { !staged.exists() || staged.delete() }
            state.value = if (removed) state.value.copy(ready = false, issue = null, http = null)
                else state.value.copy(issue = R.string.apk_remove_failed, http = null)
        }
    }

    fun download() {
        val release = state.value.offer ?: return
        if (busy || state.value.ready) return
        state.value = state.value.copy(loading = true, percent = null, issue = null, http = null)
        active = scope.launch {
            val tmp = partial
            try {
                withContext(Dispatchers.IO) {
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
                    routed { client ->
                        val call = client.newCall(request(release.asset))
                        downloadCall = call
                        ensureActive()
                        call.execute().use { response ->
                            if (!response.isSuccessful) throw Status(response.code)
                            val input = response.body.byteStream()
                            val total = response.body.contentLength()
                            var bytes = 0L
                            var lastPercent = -1
                            tmp.outputStream().use { output ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    bytes += count
                                    if (bytes > (512L shl 20)) throw InvalidPackage()
                                    output.write(buffer, 0, count)
                                    if (total > 0) {
                                        val progress = (bytes * 100 / total).toInt()
                                        if (progress != lastPercent) {
                                            withContext(Dispatchers.Main) { state.value = state.value.copy(percent = progress) }
                                            lastPercent = progress
                                        }
                                    }
                                }
                                output.fd.sync()
                            }
                            if (total >= 0 && total != bytes) throw IOException()
                        }
                    }
                    if (verified(tmp, release.version) == null) throw InvalidPackage()
                    ensureActive()
                    if (!tmp.renameTo(staged)) throw IOException()
                }
                state.value = state.value.copy(ready = true, notice = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (isActive) state.value = state.value.copy(
                    issue = if (e is InvalidPackage) R.string.apk_invalid else R.string.apk_download_failed,
                    http = (e as? Status)?.status)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { if (tmp.exists()) tmp.delete() }
                state.value = state.value.copy(loading = false, percent = null)
                downloadCall = null
            }
        }
    }

    fun install() {
        if (!state.value.ready || busy) return
        val version = state.value.offer?.version ?: return
        active = scope.launch {
            try {
                if (withContext(Dispatchers.IO) { verified(staged, version) } == null) throw InvalidPackage()
                val allowed = pm.canRequestPackageInstalls()
                val intent = if (allowed) {
                    val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", staged)
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } else Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))
                app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                if (allowed) dismiss()
                state.value = state.value.copy(issue = if (allowed) null else R.string.apk_permission, http = null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                state.value = if (e is InvalidPackage) state.value.copy(ready = false, issue = R.string.apk_invalid)
                else state.value.copy(issue = R.string.apk_install_failed)
            }
        }
    }
}
