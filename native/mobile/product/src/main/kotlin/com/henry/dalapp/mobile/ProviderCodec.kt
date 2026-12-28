package com.henry.dalapp.mobile

import com.henry.dalapp.agent.ModelListAuth
import com.henry.dalapp.agent.ProviderModel
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.agent.ProviderType
import com.henry.dalapp.agent.ReasoningLevel
import com.henry.dalapp.agent.outputReserve
import kotlinx.serialization.json.*

internal fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
internal fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.long
internal fun JsonObject.flag(key: String) = getValue(key).jsonPrimitive.boolean
internal fun ByteArray.json() = Json.parseToJsonElement(decodeToString())

private val ProviderType.protocol: String get() = when (this) {
    ProviderType.OPENAI_COMPATIBLE -> "chat_completions"
    ProviderType.OPENAI_RESPONSES -> "responses"
    ProviderType.ANTHROPIC -> "messages"
    ProviderType.GOOGLE, ProviderType.GOOGLE_VERTEX -> "generate_content"
}

// The list request is a separate, short-lived connection. The original
// providerAuth uses native generation headers even for Google Vertex relays.
internal fun ProviderProfile.connection(revision: Long, discovery: Boolean) = buildJsonObject {
    put("service", id)
    put("revision", revision)
    put("protocol", provider.protocol)
    put("address", baseUrl.trim().ifBlank { provider.defaultBaseUrl })
    put("credential", apiKey.trim())
    put("auth", if (discovery && modelListAuth == ModelListAuth.BEARER) "bearer" else "native")
}

internal fun ProviderProfile.setting(home: String, revision: Long) = buildJsonObject {
    put("home", home)
    connection(revision, discovery = false).forEach { (k, v) -> put(k, v) }
    putJsonArray("models") {
        for (model in models) {
            val preset = toPreset(model)
            addJsonObject {
                put("name", preset.model)
                putJsonObject("record") {
                    put("id", model.id)
                    put("display_name", model.displayName)
                }
                put("token_budget", true)
                put("window", preset.contextLength)
                put("reserve", preset.outputReserve())
                put("max_output", preset.maxOutputTokens)
                put("vision", preset.supportsVision)
                put("tools", preset.supportsTools)
                put("reasoning", preset.supportsReasoning)
                put("reasoning_effort", model.reasoningLevel.name.lowercase())
                model.temperature?.let { put("temperature", it) }
            }
        }
    }
}

// The sealed connection slot owns only the connection and editor metadata
// absent from the public service. No second catalog, selection or model list.
internal fun ProviderProfile.sealInput(connection: JsonObject, stamp: Long) = buildJsonObject {
    put("connection", connection)
    put("name", name)
    put("provider", provider.name)
    put("list_auth", modelListAuth.name)
    put("updated", stamp)
}

internal fun JsonObject.profile(slot: JsonObject): ProviderProfile {
    val connection = slot.getValue("connection").jsonObject
    val provider = ProviderType.valueOf(slot.string("provider"))
    check(connection.string("service") == string("id") && connection.number("revision") == number("revision"))
    check(connection.string("protocol") == provider.protocol)
    return ProviderProfile(
        id = string("id"),
        name = slot.string("name"),
        baseUrl = connection.string("address"),
        apiKey = connection.string("credential"),
        modelListAuth = ModelListAuth.valueOf(slot.string("list_auth")),
        updatedAt = slot.number("updated"),
        provider = provider,
        models = getValue("models").jsonArray.map {
            val item = it.jsonObject
            val record = item.getValue("record").jsonObject
            check(item.flag("token_budget"))
            ProviderModel(
                id = record.string("id"),
                modelId = item.string("name"),
                displayName = record.string("display_name"),
                contextLength = item.getValue("window").jsonPrimitive.int,
                maxOutputTokens = item.getValue("max_output").jsonPrimitive.int,
                supportsVision = item.flag("vision"),
                supportsTools = item.flag("tools"),
                supportsReasoning = item.flag("reasoning"),
                reasoningLevel = ReasoningLevel.valueOf(item.string("reasoning_effort").uppercase()),
                temperature = item["temperature"]?.jsonPrimitive?.double,
            )
        },
    )
}
