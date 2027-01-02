package com.henry.dalapp.mobile

import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.contract.resident.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal fun ByteArray.json() = Json.parseToJsonElement(decodeToString())

private val ProviderType.brand get() = when (this) {
    ProviderType.OPENAI_COMPATIBLE -> WireProviderBrand.OpenAiCompatible
    ProviderType.OPENAI_RESPONSES -> WireProviderBrand.OpenAiResponses
    ProviderType.ANTHROPIC -> WireProviderBrand.Anthropic
    ProviderType.GOOGLE -> WireProviderBrand.Google
    ProviderType.GOOGLE_VERTEX -> WireProviderBrand.GoogleVertex
}

private val ModelListAuth.editor get() = when (this) {
    ModelListAuth.BEARER -> WireEditorAuth.Bearer
    ModelListAuth.NATIVE -> WireEditorAuth.Native
}
internal val WireEditorAuth.choice get() = ModelListAuth.entries.single { it.editor == this }

internal val ReasoningLevel.wire get() = when (this) {
    ReasoningLevel.OFF -> WireReasoningEffort.Off
    ReasoningLevel.AUTO -> WireReasoningEffort.Auto
    ReasoningLevel.LOW -> WireReasoningEffort.Low
    ReasoningLevel.MEDIUM -> WireReasoningEffort.Medium
    ReasoningLevel.HIGH -> WireReasoningEffort.High
    ReasoningLevel.XHIGH -> WireReasoningEffort.Xhigh
}

internal val WireReasoningEffort.level get() = ReasoningLevel.entries.single { it.wire == this }

private fun WireProviderEdit.exchange(): ByteArray {
    val input = wire().toString().encodeToByteArray()
    return try { NativeBinding.providerEdit(input) } finally { input.fill(0) }
}

private fun WireProviderEdit.readReply(): JsonElement {
    val bytes = exchange()
    return try { bytes.json() } finally { bytes.fill(0) }
}

internal fun ProviderType.endpoint(address: String) =
    WireEndpointForm.read(WireProviderEdit.Endpoint(brand, address).readReply())

private fun ProviderModel.form() = WireModelForm(
    id, modelId, displayName, contextLength, maxOutputTokens, supportsVision,
    supportsReasoning, supportsTools, reasoningLevel.wire, temperature,
)

private fun WireModelForm.render() = ProviderModel(
    id, model, display_name, context, output, vision, reasoning, tools, effort.level, temperature,
)

internal fun modelIdentity(model: String, existing: Set<String>) =
    WireModelIdentity.read(WireProviderEdit.Identity(model, existing.toList()).readReply())

internal fun WireModelSuggestion.editorModel() = WireModelForm.read(WireProviderEdit.Suggested(
    java.util.UUID.randomUUID().toString(), name, vision, reasoning, tools, reasoning_effort,
).readReply()).render()

internal fun ProviderModel.edited(
    context: String = contextLength.toString(), output: String = maxOutputTokens.toString(),
    temperature: String = this.temperature?.toString().orEmpty(),
) = WireModelForm.read(WireProviderEdit.Model(form(), context, output, temperature).readReply()).render()

private fun ProviderProfile.input(revision: Long) = WireProviderInput(
    id, revision, provider.brand, baseUrl, apiKey, modelListAuth.editor,
)

internal fun ProviderProfile.discoveryInput() = WireProviderEdit.Discovery(input(1)).exchange()

internal fun ProviderProfile.serviceInput(home: String, revision: Long) =
    WireProviderEdit.Save(home, input(revision), models.map { it.form() }).exchange()

// Android's private vault envelope is not a second service catalog. Its connection
// is opaque when stored or handed to a host, preserving the exact native fields.
private const val CONNECTION = "connection"
private val slotJson = Json { ignoreUnknownKeys = true }

@Serializable
private class SealedProfileSlot(
    @SerialName(CONNECTION) val connection: JsonObject,
    val name: String,
    val provider: ProviderType,
    @SerialName("list_auth") val listAuth: ModelListAuth,
    val updated: Long,
)

// Runtime and paired hosts need only the connection, even if editor metadata is unreadable.
internal fun ByteArray.sealedConnection() = json().jsonObject.getValue(CONNECTION).jsonObject

internal fun ProviderProfile.sealInput(connection: ByteArray, stamp: Long): ByteArray =
    slotJson.encodeToString(SealedProfileSlot.serializer(),
        SealedProfileSlot(connection.json().jsonObject, name, provider, modelListAuth, stamp)).encodeToByteArray()

internal fun WireService.profile(bytes: ByteArray): ProviderProfile {
    val slot = slotJson.decodeFromString(SealedProfileSlot.serializer(), bytes.decodeToString())
    val restored = WireRestoredProvider.read(WireProviderEdit.Restore(
        slot.provider.brand, this, WireConnection.read(slot.connection),
    ).readReply())
    return ProviderProfile(
        id = id, name = slot.name, provider = slot.provider,
        baseUrl = restored.address, apiKey = restored.credential,
        modelListAuth = slot.listAuth, updatedAt = slot.updated,
        models = restored.models.map { it.render() },
    )
}
