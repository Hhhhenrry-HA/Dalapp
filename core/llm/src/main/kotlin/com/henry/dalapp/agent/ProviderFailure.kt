package com.henry.dalapp.agent

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Headers

/** Use the provider's structured fields only. A status mentioned in assistant text is not a failure. */
private val transientStatuses = setOf(408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 529)
internal fun transientStatus(status: Int?) = status in transientStatuses

private val permanentErrors = setOf(
    "insufficient_quota", "insufficient_user_quota", "billing_hard_limit_reached", "billing_error",
    "invalid_api_key", "authentication_error", "permission_error", "invalid_request_error",
    "context_length_exceeded", "permission_denied", "unauthenticated", "invalid_argument",
    "content_filter", "content_policy_violation", "account_deactivated", "model_not_found",
)

private fun JsonObject.errorFields() = listOf("code", "type", "status", "status_code").mapNotNull { key ->
    (this[key] as? JsonPrimitive)?.content?.lowercase()
}

internal fun permanentHttpError(body: String): Boolean {
    val root = parseJsonObject(body) ?: return false
    return (root.errorFields() + root["error"].obj()?.errorFields().orEmpty()).any {
        val status = it.toIntOrNull()
        it in permanentErrors || (status != null && status in 400..499 && !transientStatus(status))
    }
}

internal fun streamFailure(detail: String, error: JsonObject?): ProviderProtocolException {
    val fields = error?.errorFields().orEmpty()
    val numeric = fields.firstNotNullOfOrNull { it.toIntOrNull()?.takeIf { code -> code in 400..599 } }
    val status = when {
        fields.any { it in permanentErrors } -> null
        numeric != null -> numeric
        "overloaded_error" in fields || "unavailable" in fields -> 503
        "rate_limit_error" in fields || "rate_limit_exceeded" in fields -> 429
        "server_error" in fields || "internal_server_error" in fields || "internal" in fields -> 500
        else -> null
    }
    return ProviderProtocolException(ProviderMessages.streamError(detail), status)
}

internal fun retryAfterMillis(headers: Headers, nowMillis: Long = System.currentTimeMillis()): Long? {
    fun duration(value: String, scale: Int): Long? = value.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it >= 0 }?.let { ceil(it * scale).toLong() }
    val ms = headers["retry-after-ms"]?.let { duration(it, 1) }
    val seconds = headers["Retry-After"]?.let { value ->
        duration(value, 1000) ?: runCatching {
            val until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            (until - nowMillis).coerceAtLeast(0)
        }.getOrNull()
    }
    return listOfNotNull(ms, seconds).maxOrNull()
}
