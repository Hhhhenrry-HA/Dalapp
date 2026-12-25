package com.henry.dalapp.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okio.Source

private val failures = setOf("error", "response.failed", "response.incomplete")
private const val FAILED = "GPT 绘图未成功完成，未自动重试。"
private const val MISSING = "GPT 绘图没有返回完整图片，未自动重试。"

private fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun JsonObject.checkStatus(errorEvent: Boolean = false) {
    imageServiceError(ImageGenProvider.GPT_RESPONSES, errorEvent = errorEvent)?.let { throw it }
    if (field("status") in setOf("failed", "incomplete", "cancelled")) {
        throw ImageServiceFailure(FAILED)
    }
}

private fun JsonObject.finishedImage(): String? {
    if (field("type") != "image_generation_call") return null
    // Keep the failed slot, never its payload. Only a successful terminal response can publish siblings.
    if ((this["error"] ?: JsonNull) != JsonNull || "status" in this && field("status") != "completed") return ""
    return (this["result"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
}

/** The terminal output is authoritative. Some gateways send the items separately before completion. */
private fun JsonObject.finalImages(items: List<String>): List<String> {
    checkStatus()
    if ("status" in this && field("status") != "completed") throw ImageServiceFailure(FAILED)
    val images = if (containsKey("output")) {
        (this["output"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.finishedImage() }
    } else items
    if (images.none { it.isNotBlank() }) throw ImageServiceFailure(MISSING)
    return images
}

/** The HTTP response owns the source. Return at completion, even if the proxy holds the socket open. */
internal fun readResponseImages(source: Source): List<String> {
    val reader = source.limitedImageSource().inputStream().bufferedReader(Charsets.UTF_8)
    val items = mutableListOf<String>()
    var eventName = ""
    val data = mutableListOf<String>()
    var first = true
    while (true) {
        val line = reader.readLine()
        if (first && !line.isNullOrBlank()) {
            first = false
            if (line.trimStart().startsWith('{')) {
                val json = AgentJson.parseToJsonElement(line + "\n" + reader.readText()).jsonObject
                return json.finalImages(emptyList())
            }
        }
        when {
            line.isNullOrEmpty() -> {
                val payload = data.joinToString("\n")
                if (eventName in failures && payload.isBlank()) throw ImageServiceFailure(FAILED)
                if (payload.trim() == "[DONE]") throw ImageServiceFailure(MISSING)
                if (payload.isNotBlank()) {
                    val event = AgentJson.parseToJsonElement(payload).jsonObject
                    val type = event.field("type") ?: eventName
                    val response = event["response"] as? JsonObject
                    response?.checkStatus()
                    event.checkStatus(errorEvent = type in failures || eventName in failures)
                    when (type) {
                        "response.output_item.done" -> (event["item"] as? JsonObject)?.finishedImage()?.let { items.add(it) }
                        "response.completed" -> return response?.finalImages(items) ?: throw ImageServiceFailure(MISSING)
                    }
                }
                if (line == null) throw ImageServiceFailure(MISSING)
                data.clear()
                eventName = ""
            }
            line.startsWith("event:") -> eventName = line.substring(6).trim()
            line.startsWith("data:") -> data.add(line.substring(5).removePrefix(" "))
        }
    }
}
