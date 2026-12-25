package com.henry.dalapp.agent

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response
import okio.Timeout
import java.util.concurrent.TimeUnit

/** Only transport status establishes a rejection. A provider's diagnostic is not a billing receipt. */
internal fun mediaHttpFailureCategory(code: Int?): MediaFailure? = when (code) {
    401, 403 -> MediaFailure.AUTHORIZATION
    402 -> MediaFailure.BALANCE
    429 -> MediaFailure.BUSY
    400, 404, 413, 422 -> MediaFailure.REJECTED
    else -> null
}

private const val UNKNOWN_REASON = "服务未提供可识别的错误原因。"
private const val FETCH_FAILED = "无法取回绘图结果。"
private const val MAX_ERROR_BYTES = 16 * 1024L

/** Successful streams belong to the image decoder. Do not wait for bytes from a live SSE connection. */
internal fun Response.imageServiceError(
    provider: ImageGenProvider,
    afterSubmission: Boolean = false,
    editing: Boolean = false,
    novelStream: Boolean = false,
): ImageServiceFailure? {
    if (isSuccessful) return null
    // A storage host can return e.g. 403 even though the generation itself completed.
    if (afterSubmission) return imageFailure(provider, code, FETCH_FAILED, confirmed = null)
    val rejection = mediaHttpFailureCategory(code)
    val reason = imageServiceReason(provider) ?: when (code) {
        401 -> MediaFailure.AUTHENTICATION
        403 -> MediaFailure.PERMISSION
        else -> null
    }
    val detail = when {
        reason != null -> reason.explanation
        provider == ImageGenProvider.OPENAI && editing && code == 404 ->
            "未找到改图接口，请检查模型和转发地址。"
        provider == ImageGenProvider.NOVELAI && code == 404 -> {
            val path = if (novelStream) NOVEL_V5_PATH else NOVEL_IMAGE_PATH
            "未找到绘图接口，请检查反代是否转发了 $path。"
        }
        provider == ImageGenProvider.NOVELAI && code == 402 -> "请检查 NovelAI 点数。"
        else -> rejection?.explanation ?: UNKNOWN_REASON
    }
    return imageFailure(provider, code, detail, confirmed = rejection?.let { reason ?: it })
}

/** For a decoded JSON success response, inspect only the explicit error, not image data or generated text. */
internal fun JsonObject.imageServiceError(
    provider: ImageGenProvider,
    httpStatus: Int = 200,
    afterSubmission: Boolean = false,
    errorEvent: Boolean = false,
): ImageServiceFailure? {
    val error = this["error"]?.takeUnless { it is JsonNull } ?: if (errorEvent) this else return null
    val detail = if (afterSubmission) FETCH_FAILED else error.imageServiceReason(provider)?.explanation ?: UNKNOWN_REASON
    return imageFailure(provider, httpStatus, detail, confirmed = null)
}

private fun imageFailure(provider: ImageGenProvider, status: Int, detail: String, confirmed: MediaFailure?): ImageServiceFailure {
    val note = if (confirmed == null) "结果未确认，请先核对用量。" else ""
    return ImageServiceFailure("${provider.labelZh}（HTTP $status）：$detail${note}未自动重试。",
        status, confirmedFailure = confirmed)
}

/** Reject oversized or truncated documents rather than interpreting a prefix. Never propagate a provider exception. */
internal fun Response.imageServiceReason(provider: ImageGenProvider): MediaFailure? {
    if (isSuccessful) return null
    return try {
        val length = body.contentLength()
        if (length > MAX_ERROR_BYTES || body.contentType()?.subtype == "event-stream") return null
        val source = body.source()
        // An optional diagnostic must not inherit the generation timeout on an open connection.
        val limit = Timeout().timeout(1, TimeUnit.SECONDS).deadline(1, TimeUnit.SECONDS)
        val bytes = source.timeout().intersectWith(limit) {
            when {
                length >= 0 -> source.readByteArray(length)
                source.request(MAX_ERROR_BYTES + 1) -> null
                else -> source.readByteArray(source.buffer.size)
            }
        } ?: return null
        val text = bytes.decodeToString(throwOnInvalidSequence = true)
        val root = AgentJson.parseToJsonElement(text) as? JsonObject ?: return null
        (root["error"] ?: root).imageServiceReason(provider)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/** Bound traversal of an already parsed error independently of the enclosing image response. */
private fun JsonElement.withinErrorBudget(): Boolean {
    var remaining = MAX_ERROR_BYTES
    fun visit(value: JsonElement, depth: Int): Boolean {
        if (depth > 16 || --remaining < 0) return false
        return when (value) {
            is JsonObject -> value.all { (key, child) ->
                remaining -= key.length
                remaining >= 0 && visit(child, depth + 1)
            }
            is JsonArray -> value.all { visit(it, depth + 1) }
            is JsonPrimitive -> {
                remaining -= value.content.length
                remaining >= 0
            }
        }
    }
    return visit(this, 0)
}

private fun JsonObject.token(key: String): String? = (this[key] as? JsonPrimitive)
    ?.takeIf { it.isString && it.content.length in 1..80 }?.content

private fun JsonElement.imageServiceReason(provider: ImageGenProvider): MediaFailure? {
    val error = this as? JsonObject ?: return null
    if (!error.withinErrorBudget()) return null
    if (provider == ImageGenProvider.GEMINI) {
        val details = (error["details"] as? JsonArray).orEmpty()
        val reasons = details.mapNotNull { item ->
            val info = item as? JsonObject ?: return@mapNotNull null
            if (info.token("@type") != "type.googleapis.com/google.rpc.ErrorInfo") return@mapNotNull null
            reasonFor(info.token("reason"))
        }.distinct()
        if (reasons.isNotEmpty()) return reasons.singleOrNull()
    }
    return reasonFor(error.token("reason")) ?: reasonFor(error.token("code"))
        ?: reasonFor(error.token("type")) ?: reasonFor(error.token("status"))
}

/** Exact protocol identifiers only. In particular, a message, a URL or a numeric body code is not evidence. */
private fun reasonFor(token: String?): MediaFailure? = when (token) {
    "invalid_api_key", "API_KEY_INVALID" -> MediaFailure.INVALID_KEY
    "api_key_expired", "API_KEY_EXPIRED" -> MediaFailure.EXPIRED_KEY
    "authentication_error", "unauthenticated", "UNAUTHENTICATED" -> MediaFailure.AUTHENTICATION
    "permission_error", "permission_denied", "PERMISSION_DENIED", "API_KEY_SERVICE_BLOCKED",
    "API_KEY_HTTP_REFERRER_BLOCKED", "API_KEY_IP_ADDRESS_BLOCKED" -> MediaFailure.PERMISSION
    "insufficient_balance" -> MediaFailure.BALANCE
    "billing_hard_limit_reached", "billing_error", "BILLING_DISABLED" -> MediaFailure.BILLING
    "insufficient_quota", "insufficient_user_quota", "quota_exceeded", "QUOTA_EXCEEDED" -> MediaFailure.QUOTA
    "rate_limit_error", "rate_limit_exceeded", "RATE_LIMIT_EXCEEDED" -> MediaFailure.RATE_LIMIT
    "model_not_found", "MODEL_NOT_FOUND" -> MediaFailure.MODEL_NOT_FOUND
    "model_unavailable", "MODEL_UNAVAILABLE" -> MediaFailure.MODEL_UNAVAILABLE
    "channel_not_found", "channel_unavailable", "no_available_channel" -> MediaFailure.CHANNEL
    "upstream_authentication_error" -> MediaFailure.UPSTREAM_AUTH
    "upstream_error", "upstream_unavailable" -> MediaFailure.UPSTREAM
    else -> null
}
