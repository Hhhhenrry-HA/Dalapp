package com.henry.dalapp.agent

import java.io.IOException
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageServiceErrorsTest {
    private val google = ImageGenProvider.GEMINI
    private val secret = "private-test-token"

    private fun response(code: Int, body: ResponseBody) = Response.Builder()
        .request(Request.Builder().url("https://fixture.invalid/?key=$secret").build())
        .protocol(Protocol.HTTP_1_1).code(code).message(secret).body(body).build()

    private fun classify(json: String, provider: ImageGenProvider = google) =
        response(400, json.toResponseBody()).use { it.imageServiceReason(provider) }

    @Test fun onlyRecognizedIdentifiersDistinguishServiceFailures() {
        val cases = mapOf(
            "invalid_api_key" to MediaFailure.INVALID_KEY,
            "api_key_expired" to MediaFailure.EXPIRED_KEY,
            "authentication_error" to MediaFailure.AUTHENTICATION,
            "permission_denied" to MediaFailure.PERMISSION,
            "insufficient_balance" to MediaFailure.BALANCE,
            "insufficient_quota" to MediaFailure.QUOTA,
            "rate_limit_exceeded" to MediaFailure.RATE_LIMIT,
            "model_not_found" to MediaFailure.MODEL_NOT_FOUND,
            "channel_not_found" to MediaFailure.CHANNEL,
            "upstream_authentication_error" to MediaFailure.UPSTREAM_AUTH,
            "upstream_error" to MediaFailure.UPSTREAM,
        )
        for ((id, expected) in cases) {
            assertEquals(expected, classify("""{"error":{"code":"$id","type":"invalid_request_error"}}"""))
        }
        assertEquals(MediaFailure.QUOTA, classify("""{"error":{"type":"insufficient_quota","code":429}}"""))
        assertEquals(MediaFailure.RATE_LIMIT, classify("""{"code":"rate_limit_error"}"""))
        for (json in listOf(
            """{"error":{"message":"invalid_api_key","metadata":{"code":"invalid_api_key"}}}""",
            """{"error":{"code":"invalid_api_key $secret"}}""",
            """{"error":{"code":401,"status":"RESOURCE_EXHAUSTED"}}""",
            """{"error":{"code":{"reason":"API_KEY_INVALID"}}}""",
            """{"error":{"details":[{"reason":"API_KEY_EXPIRED"}]}}""",
            """{"error":"invalid_api_key"}""",
            """{"result":{"code":"model_not_found"}}""",
        )) assertNull(classify(json))
    }

    @Test fun geminiErrorInfoIsMoreSpecificThanItsStatus() {
        for ((id, expected) in listOf("API_KEY_INVALID" to MediaFailure.INVALID_KEY,
            "API_KEY_EXPIRED" to MediaFailure.EXPIRED_KEY, "QUOTA_EXCEEDED" to MediaFailure.QUOTA)) {
            val json = """{"error":{"code":403,"status":"PERMISSION_DENIED","details":[
                {"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"$id","metadata":{"key":"$secret"}}]}}"""
            assertEquals(expected, classify(json))
            assertEquals(MediaFailure.PERMISSION, classify(json, ImageGenProvider.OPENAI))
        }
    }

    @Test fun diagnosticsCannotChangeTheTransportOutcomeOrLeakProviderData() {
        val raw = """{"error":{"code":"invalid_api_key","message":"$secret","status_code":401}}"""
        for (provider in ImageGenProvider.entries.filterNot { it == ImageGenProvider.NONE }) {
            for ((http, outcome) in listOf(401 to ToolOutcomeStatus.FAILED, 503 to ToolOutcomeStatus.UNCONFIRMED)) {
                val failure = response(http, raw.toResponseBody()).use { checkNotNull(it.imageServiceError(provider)) }
                assertEquals(http, failure.httpStatus)
                assertEquals(if (http == 401) MediaFailure.INVALID_KEY else null, failure.confirmedFailure)
                assertNull(failure.cause)
                val result = failure.mediaToolFailure(checkNotNull(failure.message))
                assertEquals(outcome, result.status)
                assertFalse(secret in result.contentJson)
                assertFalse("invalid_api_key" in result.contentJson)
            }
        }
        val rejected = response(401, """{"error":{"code":"upstream_authentication_error"}}""".toResponseBody()).use {
            checkNotNull(it.imageServiceError(google))
        }
        assertEquals(MediaFailure.UPSTREAM_AUTH, rejected.confirmedFailure)
        val download = response(403, raw.toResponseBody()).use {
            checkNotNull(it.imageServiceError(ImageGenProvider.COMFLY, afterSubmission = true))
        }
        assertEquals(403, download.httpStatus)
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, download.mediaToolFailure(checkNotNull(download.message)).status)
    }

    @Test fun successfulStreamsAreUntouchedAndAnExplicitJsonErrorIsNotASuccessReceipt() {
        val raw = """{"error":{"code":"invalid_api_key","message":"$secret"}}"""
        response(200, raw.toResponseBody()).use {
            assertNull(it.imageServiceError(google))
            assertEquals(raw, it.body.string())
        }
        val root = AgentJson.parseToJsonElement(raw).jsonObject
        val failure = checkNotNull(root.imageServiceError(google))
        assertEquals(200, failure.httpStatus)
        assertEquals(ToolOutcomeStatus.UNCONFIRMED, failure.mediaToolFailure(checkNotNull(failure.message)).status)
        assertFalse(secret in checkNotNull(failure.message))
        for (json in listOf("""{"error":null}""", """{"data":[{"error":"$secret"}]}""")) {
            assertNull(AgentJson.parseToJsonElement(json).jsonObject.imageServiceError(google))
        }
    }

    @Test fun gptStreamErrorsDoNotPublishEarlierItemsOrLeakProviderText() {
        val early = """data: {"type":"response.output_item.done","item":{"type":"image_generation_call","result":"EARLY"}}"""
        for (event in listOf(
            """data: {"type":"error","code":"invalid_api_key","message":"$secret"}""",
            """data: {"type":"response.failed","response":{"status":"failed","error":{"code":"insufficient_quota","message":"$secret"}}}""",
        )) {
            val failure = runCatching { readResponseImages(Buffer().writeUtf8("$early\n\n$event\n\n")) }.exceptionOrNull() as ImageServiceFailure
            assertEquals(200, failure.httpStatus)
            val result = failure.mediaToolFailure(checkNotNull(failure.message))
            assertEquals(ToolOutcomeStatus.UNCONFIRMED, result.status)
            assertFalse(secret in result.contentJson)
        }
    }

    @Test fun errorStreamsDoNotWaitForAnEndMarker() {
        val body = "data: $secret".toResponseBody("text/event-stream".toMediaType())
        response(502, body).use {
            val failure = checkNotNull(it.imageServiceError(google))
            assertEquals(502, failure.httpStatus)
            assertEquals("data: $secret", it.body.string())
            assertFalse(secret in checkNotNull(failure.message))
        }
    }

    @Test fun invalidAndOversizedBodiesPreserveTheHttpStatusWithoutReadingAnUnboundedStream() {
        val valid = """{"error":{"code":"invalid_api_key"}}"""
        val huge = valid + " ".repeat(1024 * 1024)
        for (body in listOf("<html>$secret</html>", valid.dropLast(1), huge, "[$secret]")) {
            assertNull(classify(body))
            response(401, body.toResponseBody()).use {
                val failure = checkNotNull(it.imageServiceError(google))
                assertEquals(401, failure.httpStatus)
                assertFalse(secret in checkNotNull(failure.message))
            }
        }
        for (broken in listOf(false, true)) {
            val bytes = Buffer().writeUtf8(huge)
            val body = object : ResponseBody() {
                private val input = object : ForwardingSource(bytes) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (broken) throw IOException(secret)
                        return super.read(sink, byteCount)
                    }
                }.buffer()
                override fun contentLength() = -1L
                override fun contentType() = null
                override fun source() = input
            }
            response(503, body).use {
                val failure = checkNotNull(it.imageServiceError(google))
                assertEquals(503, failure.httpStatus)
                assertNull(failure.cause)
                assertFalse(secret in checkNotNull(failure.message))
                assertTrue(bytes.size > huge.length / 2L)
            }
        }
    }
}
