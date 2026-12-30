package com.henry.dalapp.network

import android.webkit.WebView
import okhttp3.HttpUrl
import androidx.webkit.*
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

// Rust calls this from the Android browser entry point. This is a local
// public-suffix lookup; no request, DNS or proxy selection is involved.
@androidx.annotation.Keep
internal object BrowserDomains {
    @JvmStatic fun registrable(host: String): String? =
        HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain()
}

@Serializable
internal data class SiteGrant(val assistant: String, val origin: String)

@Serializable
internal data class SiteClear(val site: String, val revision: Long)

@Serializable
internal class BrowserProfiles(val profile: String, val revision: Long, val enabled: Boolean, val grants: List<SiteGrant>, val clearing: SiteClear? = null)

internal suspend fun AndroidResident.browserCall(
    action: String, bytes: ByteArray? = null, fields: JsonObjectBuilder.() -> Unit = {}
) = read {
    browser(buildJsonObject { put("action", action); fields() }, bytes)
}

internal fun profileSupport() = WebView.getCurrentWebViewPackage() != null &&
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
    WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)

// The WebView provider owns the partitions. Only Rust knows which shared
// login is current; a cancelled or failed enumeration leaves the data intact.
internal suspend fun AndroidResident.removeRetiredProfiles() {
    val pending = browserCall("profile_cleanup")
    if (pending == JsonNull || !profileSupport()) return
    val login = Json.decodeFromJsonElement<BrowserProfiles>(pending)
    if (login.clearing != null) finishSiteClear(login)
    val names = ProfileStore.getInstance().getAllProfileNames()
    if (names.isEmpty()) return
    val retired = browserCall("retired_profiles") {
        putJsonArray("names") { names.forEach { add(it) } }
    }
    for (name in retired.jsonArray) retireBrowserProfile(name.jsonPrimitive.content)
}

internal fun retireBrowserProfile(name: String, complete: () -> Unit = {}) {
    val store = ProfileStore.getInstance()
    val removed = try { store.deleteProfile(name) } catch (_: IllegalStateException) {
        // Android cannot remove a profile that has been loaded in this process.
        false
    }
    val profile = if (removed) null else store.getProfile(name)
    if (profile == null) return complete()
    profile.geolocationPermissions.clearAll()
    WebStorageCompat.deleteBrowsingData(profile.webStorage) { complete() }
}

internal suspend fun AndroidResident.browserSettings() =
    Json.decodeFromJsonElement<BrowserProfiles>(browserCall("settings"))

// WebView deletion cannot be cancelled once handed to Android. Serialize
// its callbacks across an Activity recreation, then acknowledge only that wipe.
private val webStorageDeletion = Mutex()

internal suspend fun AndroidResident.finishSiteClear(login: BrowserProfiles): BrowserProfiles =
    webStorageDeletion.withLock {
        val wipe = checkNotNull(login.clearing)
        val fields: JsonObjectBuilder.() -> Unit = {
            put("profile", login.profile)
            put("revision", wipe.revision)
            put("site", wipe.site)
        }
        val site = browserCall("site_target", fields = fields).jsonPrimitive.content
        withContext(NonCancellable) {
            val stored = ProfileStore.getInstance().getProfile(login.profile)
            if (stored != null) {
                val done = CompletableDeferred<Unit>()
                val actual = WebStorageCompat.deleteBrowsingDataForSite(stored.webStorage, site) { done.complete(Unit) }
                done.await()
                check(actual == site)
            }
            Json.decodeFromJsonElement<BrowserProfiles>(browserCall("site_cleared", fields = fields))
        }
    }

internal suspend fun AndroidResident.changeLogin(
    before: BrowserProfiles, action: String, enabled: Boolean? = null, site: String? = null, input: String? = null, grant: SiteGrant? = null,
): BrowserProfiles {
    val next = Json.decodeFromJsonElement<BrowserProfiles>(browserCall(action) {
        put("revision", before.revision)
        if (enabled != null) put("enabled", enabled)
        if (site != null) {
            put("site", site)
            put("input", checkNotNull(input))
        }
        if (grant != null) put("grant", Json.encodeToJsonElement(grant))
    })
    if (before.profile != next.profile) {
        val done = CompletableDeferred<Unit>()
        retireBrowserProfile(before.profile) { done.complete(Unit) }
        done.await()
    }
    return if (site != null) finishSiteClear(next) else next
}
