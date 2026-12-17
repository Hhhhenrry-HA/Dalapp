package com.henry.dalapp.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import android.provider.Settings
import androidx.core.content.FileProvider
import com.henry.dalapp.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

const val APP_REPO_OWNER = "Hhhhenrry-HA"
const val APP_REPO_NAME = "Dalapp"
private const val LATEST_RELEASE_API_URL =
    "https://api.github.com/repos/$APP_REPO_OWNER/$APP_REPO_NAME/releases/latest"

sealed interface UpdateCheckState {
    data object Idle : UpdateCheckState
    data object Checking : UpdateCheckState
    data class UpToDate(val currentVersion: String) : UpdateCheckState
    data class Available(val info: UpdateInfo) : UpdateCheckState
    data class Failed(val message: String) : UpdateCheckState
}

sealed interface UpdateInstallState {
    data object Idle : UpdateInstallState
    data class Downloading(val fileName: String, val progress: Float?) : UpdateInstallState
    data class ReadyToInstall(val file: File, val fileName: String) : UpdateInstallState
    data class Failed(val message: String) : UpdateInstallState
}

@Serializable
data class UpdateDownload(
    val name: String,
    val url: String,
    val size: String,
)

@Serializable
data class UpdateInfo(
    val version: String,
    val publishedAt: String,
    val changelog: String,
    val downloads: List<UpdateDownload>,
)

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val body: String? = null,
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
private data class GitHubAssetDto(
    val name: String,
    @SerialName("browser_download_url") val downloadUrl: String,
    val size: Long = 0L,
)

internal const val UPDATE_INTERVAL_MS = 30 * 60 * 1000L

internal fun nextUpdateDelay(lastCheck: Long?, now: Long): Long {
    if (lastCheck == null || now < lastCheck) return 0L
    return (UPDATE_INTERVAL_MS - (now - lastCheck)).coerceAtLeast(0L)
}

class UpdateChecker(
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val _checkState = MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val checkState: StateFlow<UpdateCheckState> = _checkState.asStateFlow()

    private val _installState = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
    val installState: StateFlow<UpdateInstallState> = _installState.asStateFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    private var lastCheck: Long? = null
    private val _announcement = MutableStateFlow<String?>(null)
    internal val announcement = _announcement.asStateFlow()

    // Scoped to the resumed activity. Recompute the remaining time on every return to the app.
    internal suspend fun checkWhileForeground() {
        while (true) {
            val remaining = nextUpdateDelay(lastCheck, SystemClock.elapsedRealtime())
            if (remaining > 0) delay(remaining) else {
                checkForUpdate(silent = true)
                delay(UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun installBusy() = when (installState.value) {
        is UpdateInstallState.Downloading, is UpdateInstallState.ReadyToInstall -> true
        else -> false
    }

    @Synchronized
    fun checkForUpdate(silent: Boolean = false) {
        // Do not replace release metadata while a particular APK is downloading or awaiting install.
        if (silent && installBusy()) return
        // A manual tap during an automatic check should also receive its result.
        if (checkJob?.isActive == true) {
            if (!silent) _checkState.value = UpdateCheckState.Checking
            return
        }
        lastCheck = SystemClock.elapsedRealtime()
        if (!silent) {
            _announcement.value = null
            _checkState.value = UpdateCheckState.Checking
        }
        checkJob = scope.launch(Dispatchers.IO) {
            fun report(result: UpdateCheckState) = synchronized(this@UpdateChecker) {
                checkJob = null
                if (_checkState.value == UpdateCheckState.Checking) {
                    _checkState.value = result
                } else if (silent && result is UpdateCheckState.Available && !installBusy()) {
                    val previous = (_checkState.value as? UpdateCheckState.Available)?.info?.version
                    _checkState.value = result
                    if (previous != result.info.version) _announcement.value = result.info.version
                }
            }
            try {
                val req = Request.Builder()
                    .url(LATEST_RELEASE_API_URL)
                    .get()
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "Dalapp ${BuildConfig.VERSION_NAME} #${BuildConfig.VERSION_CODE}")
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    when {
                        res.isSuccessful -> {
                            val info = parseGitHubRelease(res.body.string(), json)
                            report(if (SemVersion(info.version) > SemVersion(BuildConfig.VERSION_NAME)) {
                                UpdateCheckState.Available(info)
                            } else UpdateCheckState.UpToDate(BuildConfig.VERSION_NAME))
                        }
                        res.code == 404 -> report(UpdateCheckState.UpToDate(BuildConfig.VERSION_NAME))
                        else -> report(UpdateCheckState.Failed("检查更新失败（HTTP ${res.code}）"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report(UpdateCheckState.Failed(e.message ?: "无法连接更新服务"))
            }
        }
    }

    fun startInAppUpdate(context: Context, download: UpdateDownload) {
        if (downloadJob?.isActive == true) return
        val appContext = context.applicationContext
        val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        val safeName = download.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(updatesDir, safeName)

        if (targetFile.isFile && targetFile.length() > 0L) {
            _installState.value = UpdateInstallState.ReadyToInstall(targetFile, download.name)
            installApk(context, targetFile)
            return
        }

        downloadJob = scope.launch(Dispatchers.IO) {
            _installState.value = UpdateInstallState.Downloading(download.name, progress = 0f)
            val tempFile = File(updatesDir, "$safeName.part")
            try {
                updatesDir.listFiles()?.forEach { existing ->
                    if (existing != tempFile && existing != targetFile) {
                        existing.delete()
                    }
                }
                val req = Request.Builder()
                    .url(download.url)
                    .get()
                    .header("User-Agent", "Dalapp ${BuildConfig.VERSION_NAME} #${BuildConfig.VERSION_CODE}")
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("下载失败（HTTP ${res.code}）")
                    val body = res.body
                    val totalBytes = body.contentLength()
                    var downloaded = 0L
                    var lastPct = -1
                    body.byteStream().use { input ->
                        tempFile.outputStream().use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (totalBytes > 0L) {
                                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        _installState.value = UpdateInstallState.Downloading(
                                            fileName = download.name,
                                            progress = pct / 100f,
                                        )
                                    }
                                } else if (lastPct == -1) {
                                    lastPct = 0
                                    _installState.value = UpdateInstallState.Downloading(
                                        fileName = download.name,
                                        progress = null,
                                    )
                                }
                            }
                        }
                    }
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.copyTo(targetFile, overwrite = true)
                    tempFile.delete()
                }
                _installState.value = UpdateInstallState.ReadyToInstall(targetFile, download.name)
                installApk(appContext, targetFile)
            } catch (e: CancellationException) {
                tempFile.delete()
                _installState.value = UpdateInstallState.Idle
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                _installState.value = UpdateInstallState.Failed(e.message ?: "下载更新失败")
            }
        }
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile) {
            _installState.value = UpdateInstallState.Idle
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(permissionIntent) }
            return false
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(installIntent)
            true
        }.onFailure {
            _installState.value = UpdateInstallState.Failed(it.message ?: "无法调起系统安装器")
        }.getOrDefault(false)
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _installState.value = UpdateInstallState.Idle
    }
}

internal fun parseGitHubRelease(rawJson: String, json: Json = Json { ignoreUnknownKeys = true }): UpdateInfo {
    val dto = json.decodeFromString<GitHubReleaseDto>(rawJson)
    val version = dto.tagName.trim().removePrefix("v").removePrefix("V")
    val downloads = dto.assets
        .filter { it.name.endsWith(".apk", ignoreCase = true) }
        .map { asset ->
            UpdateDownload(
                name = asset.name,
                url = asset.downloadUrl,
                size = formatApkSize(asset.size),
            )
        }
    return UpdateInfo(
        version = version,
        publishedAt = dto.publishedAt ?: dto.createdAt.orEmpty(),
        changelog = dto.body?.trim().orEmpty(),
        downloads = downloads,
    )
}

internal fun selectBestUpdateDownload(
    downloads: List<UpdateDownload>,
    supportedAbis: List<String> = Build.SUPPORTED_ABIS.toList(),
): UpdateDownload? {
    if (downloads.isEmpty()) return null
    for (abi in supportedAbis) {
        val matched = downloads.firstOrNull { it.name.contains(abi, ignoreCase = true) }
        if (matched != null) return matched
    }
    return downloads.firstOrNull { it.name.contains("universal", ignoreCase = true) }
        ?: downloads.first()
}

internal fun formatApkSize(bytes: Long): String {
    if (bytes <= 0L) return "未知大小"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}

class SemVersion(val raw: String) : Comparable<SemVersion> {
    private val parsed = parse(raw)

    override fun compareTo(other: SemVersion): Int {
        val maxLen = maxOf(parsed.core.size, other.parsed.core.size)
        for (i in 0 until maxLen) {
            val a = parsed.core.getOrElse(i) { 0 }
            val b = other.parsed.core.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        val aPre = parsed.prerelease
        val bPre = other.parsed.prerelease
        return when {
            aPre == null && bPre == null -> 0
            aPre == null -> 1
            bPre == null -> -1
            else -> comparePrerelease(aPre, bPre)
        }
    }

    override fun equals(other: Any?): Boolean = other is SemVersion && compareTo(other) == 0

    override fun hashCode(): Int = parsed.hashCode()

    private data class Parsed(val core: List<Int>, val prerelease: List<String>?)

    companion object {
        private fun parse(raw: String): Parsed {
            val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
            val parts = cleaned.split('-', limit = 2)
            val core = parts[0].split('.').map { it.toIntOrNull() ?: 0 }
            val pre = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.split('.')
            return Parsed(core, pre)
        }

        private fun comparePrerelease(a: List<String>, b: List<String>): Int {
            val max = maxOf(a.size, b.size)
            for (i in 0 until max) {
                if (i >= a.size) return -1
                if (i >= b.size) return 1
                val aNum = a[i].toIntOrNull()
                val bNum = b[i].toIntOrNull()
                val cmp = when {
                    aNum != null && bNum != null -> aNum.compareTo(bNum)
                    aNum != null -> -1
                    bNum != null -> 1
                    else -> a[i].compareTo(b[i])
                }
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}
