package com.henry.dalapp.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import android.provider.Settings
import android.app.Application
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.henry.dalapp.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    data class Downloading(val fileName: String, val progress: Float?, val waiting: Boolean = false) : UpdateInstallState
    data class ReadyToInstall(val uri: Uri, val fileName: String) : UpdateInstallState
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
    app: Application,
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = com.henry.dalapp.network.NetworkRoute.httpBuilder()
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
    private val downloads = UpdateDownloads(app, _installState)
    private val restored = scope.launch(Dispatchers.IO) {
        downloads.restore()?.let { (release, state) ->
            _checkState.value = UpdateCheckState.Available(release)
            _installState.value = state
        }
    }

    // The system owns the transfer. Only its progress observation follows the activity.
    internal suspend fun observeDownload() {
        restored.join()
        installState.map { it is UpdateInstallState.Downloading }.distinctUntilChanged().collectLatest { running ->
            if (!running && installState.value !is UpdateInstallState.ReadyToInstall) return@collectLatest
            do {
                downloads.refresh()
                if (!running) break
                delay(750)
            } while (installState.value is UpdateInstallState.Downloading)
        }
    }

    @Volatile private var lastCheck: Long? = null
    private val _announcement = MutableStateFlow<String?>(null)
    internal val announcement = _announcement.asStateFlow()

    // Scoped to the resumed activity. Recompute the remaining time on every return to the app.
    internal suspend fun checkWhileForeground() {
        restored.join()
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
        if (!restored.isCompleted) {
            scope.launch { restored.join(); checkForUpdate(silent) }
            return
        }
        if (installBusy()) return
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
                if (installBusy()) return@synchronized
                if (_checkState.value == UpdateCheckState.Checking) {
                    _checkState.value = result
                } else if (silent && result is UpdateCheckState.Available) {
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

    @Synchronized
    fun startInAppUpdate(download: UpdateDownload) {
        val release = (_checkState.value as? UpdateCheckState.Available)?.info ?: return
        if (!restored.isCompleted || download !in release.downloads || installBusy()) return
        _announcement.value = null
        _installState.value = UpdateInstallState.Downloading(download.name, null)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { downloads.start(release, download) }
    }

    fun cancelDownload() {
        if (installBusy()) scope.launch(start = CoroutineStart.UNDISPATCHED) { downloads.cancel() }
    }

    fun installApk(context: Context, uri: Uri) {
        if ((_installState.value as? UpdateInstallState.ReadyToInstall)?.uri != uri) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val permissionIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(permissionIntent) }.onFailure {
                android.widget.Toast.makeText(context, "请在系统设置中允许 Dalapp 安装应用", android.widget.Toast.LENGTH_LONG).show()
            }
            return
        }
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(installIntent) }.onFailure {
            android.widget.Toast.makeText(context, "无法打开安装器，请检查系统设置或重新下载", android.widget.Toast.LENGTH_LONG).show()
        }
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
