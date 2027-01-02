package com.henry.dalapp.network

import android.webkit.WebView
import okhttp3.HttpUrl
import androidx.webkit.*
import com.henry.dalapp.mobile.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.henry.dalapp.contract.resident.WireBrowserCommand as Browser
import com.henry.dalapp.contract.resident.WireLogin as BrowserProfiles
import kotlinx.serialization.json.*

// Rust calls this from the Android browser entry point. This is a local
// public-suffix lookup; no request, DNS or proxy selection is involved.
@androidx.annotation.Keep
internal object BrowserDomains {
    @JvmStatic fun registrable(host: String): String? =
        HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain()
}

internal suspend fun AndroidResident.browserCall(request: Browser, bytes: ByteArray? = null) =
    read { browser(request, bytes) }
internal fun profileSupport() = WebView.getCurrentWebViewPackage() != null &&
    WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
    WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)

// The WebView provider owns the partitions. Only Rust knows which shared
// login is current; a cancelled or failed enumeration leaves the data intact.
internal suspend fun AndroidResident.removeRetiredProfiles() {
    val pending = browserCall(Browser.ProfileCleanup)
    if (pending == JsonNull || !profileSupport()) return
    val login = BrowserProfiles.read(pending)
    if (login.clearing != null) finishSiteClear(login)
    val names = ProfileStore.getInstance().getAllProfileNames()
    if (names.isEmpty()) return
    val retired = browserCall(Browser.RetiredProfiles(names.toList()))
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
    BrowserProfiles.read(browserCall(Browser.Settings))

// WebView deletion cannot be cancelled once handed to Android. Serialize
// its callbacks across an Activity recreation, then acknowledge only that wipe.
private val webStorageDeletion = Mutex()

internal suspend fun AndroidResident.finishSiteClear(login: BrowserProfiles): BrowserProfiles =
    webStorageDeletion.withLock {
        val wipe = checkNotNull(login.clearing)
        val site = browserCall(Browser.SiteTarget(login.profile, wipe)).jsonPrimitive.content
        withContext(NonCancellable) {
            val stored = ProfileStore.getInstance().getProfile(login.profile)
            if (stored != null) {
                val done = CompletableDeferred<Unit>()
                val actual = WebStorageCompat.deleteBrowsingDataForSite(stored.webStorage, site) { done.complete(Unit) }
                done.await()
                check(actual == site)
            }
            BrowserProfiles.read(browserCall(Browser.SiteCleared(login.profile, wipe)))
        }
    }

internal suspend fun AndroidResident.changeLogin(before: BrowserProfiles, action: Browser): BrowserProfiles {
    val next = BrowserProfiles.read(browserCall(action))
    if (before.profile != next.profile) {
        val done = CompletableDeferred<Unit>()
        retireBrowserProfile(before.profile) { done.complete(Unit) }
        done.await()
    }
    return if (action is Browser.Erase) finishSiteClear(next) else next
}
