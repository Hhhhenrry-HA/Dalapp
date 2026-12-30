package com.henry.dalapp.storage

import com.henry.dalapp.agent.ProviderProfile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Explicit defaults are part of the Rust command, including automatic compression.
internal val ResidentJson = Json { encodeDefaults = true }

/** Compression choice returned by the device. Rust validates and binds it to a turn. */
@Serializable
data class CompressionPreference(
    @SerialName("percent") val autoCompactPercent: Int = DEFAULT_THRESHOLD,
    @SerialName("record") val compactionPresetId: String? = null,
) {
    companion object {
        const val DEFAULT_THRESHOLD = -1
        const val OFF = 0
        val thresholds = listOf(DEFAULT_THRESHOLD, 70, 80, 90)
    }
}

fun CompressionPreference.selectedCompactionPreset(profiles: List<ProviderProfile>) = profiles.flatMap { it.toPresets() }.singleOrNull { it.id == compactionPresetId }
