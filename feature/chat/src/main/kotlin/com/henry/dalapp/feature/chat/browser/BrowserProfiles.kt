package com.henry.dalapp.feature.chat.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.UUID

/** The phone owns the profile. Assistant IDs occur only in grants, never in the profile key. */
@SuppressLint("RequiresFeature")
internal object BrowserProfiles {
    private const val prefix = "dalapp-assistant-browser-"
    private const val prefsName = "dalapp_assistant_browser"
    private const val PROFILE = "phone.profile"
    private const val GRANTS = "allow:"
    private const val logTag = "AssistantBrowser"
    private var preferences: SharedPreferences? = null
    private var swept = false
    var deletingSite by mutableStateOf<String?>(null)
        private set
    var grants by mutableStateOf(emptySet<SiteGrant>())
        private set
    var generation by mutableStateOf(0L)
        private set

    fun supported(): Boolean = WebView.getCurrentWebViewPackage() != null &&
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)

    fun initialize(context: Context) {
        if (preferences == null) {
            preferences = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            // Never promote a development assistant partition to the phone's shared login.
            val obsolete = prefs.all.keys.filterNot { it == PROFILE || it.startsWith(GRANTS) }
            if (obsolete.isNotEmpty()) {
                val edit = prefs.edit()
                obsolete.forEach { edit.remove(it) }
                commit(edit)
            }
            grants = buildSet {
                for (key in prefs.all.keys.filter { it.startsWith(GRANTS) }) {
                    for (origin in prefs.getStringSet(key, null).orEmpty()) add(SiteGrant(key.removePrefix(GRANTS), origin))
                }
            }
        }
        if (!supported() || swept) return
        val keep = identity.current
        ProfileStore.getInstance().getAllProfileNames().filter { it.startsWith(prefix) && it != keep }.forEach(::retire)
        swept = true
    }

    val identity = BrowserIdentity(
        read = { prefs.getString(PROFILE, null) },
        store = { name ->
            val reset = name.isNullOrEmpty()
            val update = prefs.edit().putString(PROFILE, name)
            if (reset) grants.forEach { update.remove(GRANTS + it.assistant) }
            commit(update)
            if (reset) {
                grants = emptySet()
                generation++
            }
        },
        fresh = ::freshName,
    )

    fun remember(grant: SiteGrant) {
        check(identity.enabled && deletingSite == null)
        updateGrants(grants + grant)
    }

    fun revoke(where: (SiteGrant) -> Boolean) {
        val remaining = grants.filterNot(where).toSet()
        if (remaining != grants) {
            updateGrants(remaining)
            generation++
        }
    }

    private fun updateGrants(next: Set<SiteGrant>) {
        val edit = prefs.edit()
        (grants + next).map { it.assistant }.distinct().forEach { owner ->
            val origins = next.filter { it.assistant == owner }.map { it.origin }.toSet()
            if (origins.isEmpty()) edit.remove(GRANTS + owner) else edit.putStringSet(GRANTS + owner, origins)
        }
        commit(edit)
        grants = next
    }

    private fun commit(edit: SharedPreferences.Editor) {
        val previous = prefs.all
        if (edit.commit()) return
        // A failed commit still updates SharedPreferences' in-memory map.
        val rollback = prefs.edit().clear()
        previous.forEach { (key, value) -> when (value) {
            is String -> rollback.putString(key, value)
            is Set<*> -> rollback.putStringSet(key, value.filterIsInstance<String>().toSet())
            else -> error(BrowserCopy.saveError)
        } }
        rollback.apply()
        error(BrowserCopy.saveError)
    }

    fun freshName(): String = prefix + UUID.randomUUID()
    fun assign(view: WebView, name: String) = WebViewCompat.setProfile(view, name)

    /** WebKit erases the registrable domain, including subdomains, rather than just one URL. */
    fun eraseSite(site: String) {
        check(deletingSite == null)
        revoke { browserHttpUrl(it.origin).let { url -> url.host == site || url.host.endsWith(".$site") } }
        val profile = identity.current?.let { ProfileStore.getInstance().getProfile(it) } ?: return
        generation++
        deletingSite = site
        try {
            WebStorageCompat.deleteBrowsingDataForSite(profile.webStorage, site) { deletingSite = null }
        } catch (failure: RuntimeException) {
            deletingSite = null
            throw failure
        }
    }

    fun retire(name: String) {
        check(name.startsWith(prefix) && name != identity.current)
        if (!supported()) return // Unmapped names are swept when a compatible provider is available again.
        val store = ProfileStore.getInstance()
        try {
            store.deleteProfile(name)
            return
        } catch (_: IllegalStateException) {
            // Loaded profile names can only be deleted after a cold start. Never reuse a retired name.
        }
        val profile = store.getProfile(name) ?: return
        WebStorageCompat.deleteBrowsingData(profile.webStorage) { }
        profile.geolocationPermissions.clearAll()
        Log.i(logTag, "Browser profile data deletion requested; profile record will be removed at cold start")
    }

    private val prefs get() = checkNotNull(preferences) { BrowserCopy.noWindow }
}
