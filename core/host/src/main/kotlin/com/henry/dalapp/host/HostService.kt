package com.henry.dalapp.host

import com.henry.dalapp.agent.ImageGenConfig
import com.henry.dalapp.agent.WebSearchConfig
import com.henry.dalapp.speech.TtsConfig
import kotlinx.serialization.Serializable

/** A single device grant. Provider histories, ASR and Android playback preferences stay on the phone. */
@Serializable
data class HostService(
    val speech: TtsConfig? = null,
    val image: ImageGenConfig? = null,
    val search: WebSearchConfig? = null,
    val web: Boolean = false,
) {
    override fun toString() = "HostService(redacted)"
}
