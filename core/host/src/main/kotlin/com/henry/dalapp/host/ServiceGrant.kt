package com.henry.dalapp.host

import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.security.MessageDigest
import java.util.Base64

/** Per pairing and service. Digests detect edits (including a deleted child model) without
 * keeping a second API key. A deletion keeps its sequence number even after acknowledgement. */
@Serializable
data class ServiceGrant(
    val revision: Long,
    val digest: String?,
    val applied: Long = 0,
) {
    val shared get() = digest != null
    val pending get() = applied != revision

    fun confirmed(version: Long): ServiceGrant = if (version == revision) copy(applied = version) else this

    fun change(next: String?): ServiceGrant = if (next == digest) this else
        ServiceGrant(Math.addExact(revision, 1L), next, applied)

    fun reconcile(profile: ProviderProfile?): ServiceGrant = if (shared) change(profile?.let(::providerDigest)) else this
}

fun providerDigest(profile: ProviderProfile): String = contentDigest(HostWire.json.encodeToString(profile))

fun contentDigest(value: String): String = Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)),
)

/** A missing service joins automatically. A recorded removal is never an invitation to re-share. */
fun Map<String, ServiceGrant>.syncProviders(profiles: Map<String, ProviderProfile>): Map<String, ServiceGrant> =
    (keys + profiles.keys).associateWith { id ->
        get(id)?.reconcile(profiles[id]) ?: ServiceGrant(1, providerDigest(profiles.getValue(id)))
    }
