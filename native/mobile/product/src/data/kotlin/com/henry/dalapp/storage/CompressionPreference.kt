package com.henry.dalapp.storage

import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.contract.resident.WireCompactionChoice

/** Compression controls shown by Android. Rust validates and binds the wire choice to a turn. */
data class CompressionPreference(
    val autoCompactPercent: Int = DEFAULT_THRESHOLD,
    val compactionPresetId: String? = null,
) {
    companion object {
        const val DEFAULT_THRESHOLD = -1
        const val OFF = 0
        val thresholds = listOf(DEFAULT_THRESHOLD, 70, 80, 90)
    }
}

internal fun CompressionPreference.choice() = WireCompactionChoice(autoCompactPercent, compactionPresetId)

internal fun WireCompactionChoice.preference() = CompressionPreference(percent, record)

fun CompressionPreference.selectedCompactionPreset(profiles: List<ProviderProfile>) = profiles.flatMap { it.toPresets() }.singleOrNull { it.id == compactionPresetId }
