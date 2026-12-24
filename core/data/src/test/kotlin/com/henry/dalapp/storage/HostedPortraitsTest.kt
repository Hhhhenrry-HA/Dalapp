package com.henry.dalapp.storage

import com.henry.dalapp.agent.FriendExpression
import com.henry.dalapp.agent.PortraitRef
import com.henry.dalapp.host.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.UUID

class HostedPortraitsTest {
    private val owner = HostedId(UUID.randomUUID().toString(), UUID.randomUUID().toString())
    private val expected = AssistantPersona("Friend", "", "")
    private val bytes = ByteArray(HostPortraitChunk.BYTES + 7) { 42 }.also {
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()).copyInto(it)
    }
    private val ref = PortraitRef.from(bytes)
    private val next = expected.copy(expression = FriendExpression(appearance = "Short hair", portraits = listOf(ref)))
    private val current = HostAssistant(owner.assistant, expected.name, "model", revision = 8)

    @Test fun `read assembles bounded chunks and rejects changed bytes`() = runTest {
        val offsets = mutableListOf<Int>()
        suspend fun server(req: HostRequest, corrupt: Boolean): HostReply {
            assertEquals(HostPortraitActions.READ, req.action)
            val chunk = checkNotNull(req.portrait)
            assertNull(chunk.data)
            assertEquals(ref, chunk.ref)
            offsets += chunk.offset
            val payload = bytes.copyOfRange(chunk.offset, chunk.offset + chunk.length()!!)
            if (corrupt) payload[payload.lastIndex] = 0
            return HostReply(true, portrait = chunk.copy(data = Base64.getEncoder().encodeToString(payload)))
        }
        assertArrayEquals(bytes, readHostedPortrait(ref) { server(it, false) })
        assertEquals(listOf(0, HostPortraitChunk.BYTES), offsets)
        assertTrue(runCatching { readHostedPortrait(ref) { server(it, true) } }.exceptionOrNull() is IOException)
    }

    @Test fun `a concurrent edit discards only this upload and never retries the save`() = runTest {
        val requests = mutableListOf<HostRequest>()
        val result = replaceHostedPersona(owner, expected, next, mapOf(ref.id to bytes)) { request ->
            requests += request
            when (request.action) {
                HOST_PRIVATE_MEMORY_READ -> HostReply(true, assistants = listOf(current))
                HostPortraitActions.STAGE, HostPortraitActions.DISCARD -> HostReply(true)
                HostPortraitActions.SAVE -> throw HostFailure("STALE")
                else -> error("Unexpected request")
            }
        }
        assertNull(result)
        val parts = requests.filter { it.action == HostPortraitActions.STAGE }
        assertEquals(listOf(0, HostPortraitChunk.BYTES), parts.map { it.portrait!!.offset })
        assertArrayEquals(bytes, parts.map { it.portrait!!.bytes()!! }.reduce { acc, part -> acc + part })
        val save = requests.single { it.action == HostPortraitActions.SAVE }
        assertNull(save.portrait)
        assertEquals(next.expression, save.persona?.expression)
        assertEquals(9L, save.revision)
        assertEquals(listOf(save.runId), (parts.map { it.runId } + requests.single { it.action == HostPortraitActions.DISCARD }.runId).distinct())
    }

    @Test fun `a stale editor never uploads anything`() = runTest {
        val result = replaceHostedPersona(owner, expected, next, mapOf(ref.id to bytes)) { request ->
            assertEquals(HOST_PRIVATE_MEMORY_READ, request.action)
            HostReply(true, assistants = listOf(current.copy(expression = FriendExpression(gender = "Already changed"))))
        }
        assertNull(result)
    }
}
