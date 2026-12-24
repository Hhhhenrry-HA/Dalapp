package com.henry.dalapp.agent

import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import kotlinx.serialization.Serializable

/** The host owns these settings. Service settings, credentials and device-local favourites stay separate. */
@Serializable
data class FriendExpression(
    val gender: String = "",
    val appearance: String = "",
    val voice: VoiceBinding? = null,
    /** Main portrait first. Files live outside the profile and are scoped to its owner. */
    val portraits: List<PortraitRef> = emptyList(),
    val images: MediaPermission = MediaPermission.FOLLOW,
    val speech: MediaPermission = MediaPermission.FOLLOW,
) {
    fun valid(): Boolean = validGender(gender) && validAppearance(appearance) && voice?.valid() != false &&
        portraits.size <= MAX_PORTRAITS && portraits.all { it.valid() } && portraits.distinctBy { it.id }.size == portraits.size

    fun withoutPermissions() = copy(images = MediaPermission.ASK, speech = MediaPermission.ASK)

    /** An approved text proposal never grants capabilities or picks a different voice/file. */
    fun withDescription(next: FriendExpression) = copy(gender = next.gender, appearance = next.appearance)

    fun resolveSpeech(settings: TtsConfig): TtsConfig? =
        if (voice == null) settings.takeIf { it.isConfigured } else voice.resolve(settings)

    companion object {
        const val MAX_GENDER = 32
        const val MAX_APPEARANCE = 2000
        const val MAX_PORTRAITS = 4

        fun validGender(text: String) = text.length <= MAX_GENDER && text.none(Char::isISOControl)
        fun validAppearance(text: String) = text.length <= MAX_APPEARANCE
    }
}

@Serializable
enum class MediaPermission {
    FOLLOW, ALLOW, ASK, DENY;
    fun needsApproval(mode: ApprovalMode) = when (this) {
        FOLLOW -> mode == ApprovalMode.ASK
        ALLOW -> false
        ASK -> true
        DENY -> error("Disabled medium")
    }
}

@Serializable
data class VoiceBinding(val provider: TtsProvider, val voiceId: String) {
    fun valid() = (provider == TtsProvider.FISH_AUDIO || provider == TtsProvider.OPENAI) &&
        voiceId.isNotBlank() && voiceId.length <= MAX_ID && voiceId.none(Char::isISOControl) && voiceId.trim() == voiceId

    fun resolve(settings: TtsConfig): TtsConfig? = if (provider == settings.provider && valid()) {
        settings.copy(voiceId = voiceId).takeIf { it.canGenerateVoice }
    } else null

    companion object { const val MAX_ID = com.henry.dalapp.speech.MAX_VOICE_ID_CHARS }
}

@Serializable
data class PortraitRef(val id: String, val mimeType: String, val sizeBytes: Long) {
    private val format get() = ImageFileFormat.entries.singleOrNull { it.mime == mimeType && it != ImageFileFormat.GIF }
    fun valid() = sizeBytes in 1..MAX_BYTES.toLong() && format != null && digest.matches(id)
    fun matches(bytes: ByteArray) = valid() && bytes.size.toLong() == sizeBytes &&
        ImageFileFormat.detect(bytes) == format && bytes.sha256() == id

    fun attachment(bytes: ByteArray): MessageAttachment {
        require(matches(bytes))
        return MessageAttachment(name = "portrait.${requireNotNull(format).ext}", mimeType = mimeType,
            localPath = "", kind = AttachmentKind.IMAGE, sizeBytes = sizeBytes, contentSource = { bytes })
    }

    companion object {
        const val MAX_BYTES = 512 * 1024
        private val digest = Regex("[0-9a-f]{64}")
        fun from(bytes: ByteArray): PortraitRef {
            require(bytes.size in 1..MAX_BYTES)
            val type = requireNotNull(ImageFileFormat.detect(bytes)).also { require(it != ImageFileFormat.GIF) }
            return PortraitRef(bytes.sha256(), type.mime, bytes.size.toLong())
        }
    }
}

/** Only a consented, transient input to the image service. Not a chat attachment or a public profile. */
data class PortraitSubject(val name: String, val appearance: String, val references: List<MessageAttachment>)
