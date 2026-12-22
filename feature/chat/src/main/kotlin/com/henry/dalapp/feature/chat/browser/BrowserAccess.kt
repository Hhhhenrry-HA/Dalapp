package com.henry.dalapp.feature.chat.browser

import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl

internal enum class BrowserMode(val wire: String, val native: Boolean = false) {
    OFFLINE("offline"), STATIC("static"), PUBLIC("public"), INTERACTIVE("interactive", true), INCOGNITO("incognito", true),
}

internal data class SiteGrant(val assistant: String, val origin: String)

/** A grant covers one HTTPS origin for one assistant, never a whole domain or a private network. */
internal data class BrowserAccess(
    val mode: BrowserMode,
    val privateNetwork: Boolean = false,
    val restrictedOrigin: String? = null,
    val grant: SiteGrant? = null,
    val remembered: Boolean = false,
) {
    val needsApproval get() = mode.native && !remembered

    fun allowsMainFrame(url: String?): Boolean {
        val origin = restrictedOrigin ?: return true
        return url != null && try { browserHttpUrl(url).browserOrigin() == origin } catch (_: IllegalArgumentException) { false }
    }

    companion object {
        fun resolve(owner: String, args: JsonObject, saving: Boolean, allowed: (SiteGrant) -> Boolean): BrowserAccess {
            val url = args.str("url")
            val source = args.str("source")
            require((source != null) xor (url != null)) { "Provide either source or url" }
            val privateNetwork = args.switch("privateNetwork")
            if (source != null) {
                require(!privateNetwork && "mode" !in args)
                return BrowserAccess(BrowserMode.OFFLINE)
            }
            val address = browserHttpUrl(requireNotNull(url))
            val requested = args.str("mode")
            val origin = address.browserOrigin()
            val candidate = if (saving && !privateNetwork && address.isHttps && address.topPrivateDomain() != null &&
                address.host.all { it.isLetterOrDigit() || it == '.' || it == '-' } && !address.host.endsWith('.')) {
                SiteGrant(owner, origin)
            } else null
            val remembered = candidate != null && allowed(candidate)
            val mode = when (requested) {
                null -> if (remembered || privateNetwork) BrowserMode.INTERACTIVE else BrowserMode.PUBLIC
                else -> BrowserMode.entries.first { it != BrowserMode.OFFLINE && it.wire == requested }
            }
            require(!privateNetwork || mode.native)
            // Approving this invocation and remembering future approval never widen the shared profile's scope.
            return if (mode == BrowserMode.INTERACTIVE && saving) BrowserAccess(mode, privateNetwork, origin, candidate, remembered)
                else BrowserAccess(mode, privateNetwork)
        }
    }
}

internal fun HttpUrl.browserOrigin(): String = newBuilder().encodedPath("/").query(null).fragment(null).build()
    .toString().removeSuffix("/")
