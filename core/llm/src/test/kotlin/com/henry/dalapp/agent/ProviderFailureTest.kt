package com.henry.dalapp.agent

import java.net.UnknownHostException
import java.time.Instant
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderFailureTest {
    @Test fun cooldownUnderstandsHttpDateMillisecondsAndSeconds() {
        val now = Instant.parse("2026-12-17T06:00:00Z").toEpochMilli()
        assertEquals(15_000L, retryAfterMillis(Headers.headersOf("Retry-After", "Thu, 17 Dec 2026 06:00:15 GMT"), now))
        assertEquals(0L, retryAfterMillis(Headers.headersOf("Retry-After", "Thu, 17 Dec 2026 05:59:00 GMT"), now))
        assertEquals(120_000L, retryAfterMillis(Headers.headersOf("retry-after", "120", "Retry-After-Ms", "600"), now))
        assertEquals(3200L, retryAfterMillis(Headers.headersOf("Retry-After-Ms", "3200"), now))
        assertNull(retryAfterMillis(Headers.headersOf("Retry-After", "-1"), now))
    }

    @Test fun quotaAndAuthenticationOverrideTemporaryHttpStatus() {
        assertTrue(permanentHttpError("""{"error":{"type":"insufficient_quota","code":429}}"""))
        assertTrue(permanentHttpError("""{"code":"invalid_api_key"}"""))
        assertTrue(permanentHttpError("""{"error":{"code":401}}"""))
        assertTrue(permanentHttpError("""{"error":{"code":"context_length_exceeded"}}"""))
        assertFalse(permanentHttpError("""{"error":{"type":"rate_limit_error"}}"""))
        assertFalse(permanentHttpError("<html>bad gateway</html>"))
    }

    @Test fun structuredProviderEventsOnlyAllowKnownTemporaryFailures() {
        fun status(json: String) = streamFailure("status 502", parseJsonObject(json)).failureStatus
        assertEquals(503, status("""{"type":"overloaded_error"}"""))
        assertEquals(429, status("""{"code":"rate_limit_exceeded"}"""))
        assertEquals(504, status("""{"code":504}"""))
        assertEquals(502, status("""{"status":"502"}"""))
        assertNull(status("""{"message":"502"}"""))
        assertNull(status("""{"code":429,"type":"insufficient_quota"}"""))
        assertNull(status("""{"code":"content_filter"}"""))
    }

    @Test fun connectionFailuresBeforeUploadAreEligibleAndLogged() = runBlocking {
        val offline = OkHttpClient.Builder().dns { throw UnknownHostException("private host details") }.build()
        val preset = ModelPreset(name = "local", model = "test", baseUrl = "https://test.invalid/")
        val error = runCatching { DirectLlmClient(offline).streamChat(LlmChatRequest(preset, "", emptyList())) }
            .exceptionOrNull() as ProviderRequestException
        assertTrue(error.retryable)
        assertNull(error.failureStatus)
        assertTrue(error.cause is UnknownHostException)
        assertFalse(error.requestLog.errorMessage.orEmpty().contains("private host details"))
    }
}
