package com.henry.dalapp.dsh

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** DSH RPC responses returned to Dalapp by the authenticated WebView. */
object DshHttp {
    fun parseRpcResult(text: String): JsonElement? {
        val root = Json.parseToJsonElement(text).jsonObject
        val result = root["result"]?.jsonObject ?: throw DshRemoteException("client/bad-response", text.take(200))
        val ok = (result["ok"] as? JsonPrimitive)?.content == "true"
        if (!ok) {
            val error = result["error"]?.jsonObject
            throw DshRemoteException(
                code = error?.get("code")?.jsonPrimitive?.content ?: "unknown",
                message = error?.get("message")?.jsonPrimitive?.content ?: "",
                details = error?.get("details"),
            )
        }
        return result["value"]
    }
}

/** DSH business error: the HTTP request succeeded but the RPC result did not. */
class DshRemoteException(
    val code: String,
    override val message: String,
    val details: JsonElement? = null,
) : Exception("$code: $message")
