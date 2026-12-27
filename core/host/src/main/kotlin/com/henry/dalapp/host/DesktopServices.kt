package com.henry.dalapp.host

import kotlinx.serialization.Serializable

/** Local read-only service projection. No endpoints, provider documents, tokens or keys. */
@Serializable
data class DesktopServices(
    val models: List<DesktopModel>,
    val compaction: HostCompaction?,
    val userGrant: Long?,
    val services: List<String>,
    val skills: Int,
    val mcps: Int,
)

@Serializable
data class DesktopModel(val id: String, val displayName: String, val provider: String, val grant: HostModelGrant) {
    override fun toString() = if (provider.isBlank()) displayName else "$displayName · $provider"
}
