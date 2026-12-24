package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import com.henry.dalapp.speech.TtsProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Base64
import java.util.UUID

class ServerPortraitsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `only an authenticated current owner can read committed portraits after restart`() = runTest {
        val root = folder.newFolder().toPath()
        val bytes = picture(1)
        val ref = PortraitRef.from(bytes)
        val expression = FriendExpression(gender = "女", appearance = "短发", portraits = listOf(ref),
            voice = VoiceBinding(TtsProvider.FISH_AUDIO, "voice"), images = MediaPermission.ASK)
        lateinit var a: HostRequest
        lateinit var b: HostRequest
        ServerStore(root).use { store ->
            val engine = ServerEngine(store, backgroundScope, noModel)
            val device = pair(engine)
            a = create(engine, device)
            b = create(engine, device)
            val transfer = uuid()
            val stage = { offset: Int -> a.copy(action = HostPortraitActions.STAGE, revision = 1, runId = transfer,
                portrait = block(ref, bytes, offset)) }
            val read = read(a, ref)
            assertEquals("AUTH", engine.request(stage(0).copy(token = uuid())).error)
            assertEquals("UNSUPPORTED", engine.request(stage(0).copy(version = 20)).error)
            assertTrue(engine.request(stage(0)).ok)
            assertEquals("FILE_UNAVAILABLE", engine.request(read).error)
            assertTrue(engine.request(stage(HostPortraitChunk.BYTES)).ok)
            val save = a.copy(action = HostPortraitActions.SAVE, revision = 1, runId = transfer,
                persona = HostPersonaUpdate("Friend", "About", "Style", expression))
            assertEquals("INVALID_UPLOAD", engine.request(save.copy(assistantId = b.assistantId)).error)
            assertTrue(engine.request(save).ok)
            assertEquals("STALE", engine.request(save).error)
            assertEquals("AUTH", engine.request(read.copy(token = uuid())).error)
            assertEquals("FILE_UNAVAILABLE", engine.request(read.copy(assistantId = b.assistantId)).error)
            val ordinaryUpdate = a.copy(action = "update", name = "Renamed", mode = ApprovalMode.AUTO, revision = 2)
            assertEquals("INVALID", engine.request(ordinaryUpdate.copy(portrait = block(ref, bytes, 0))).error)
            assertEquals(expression, engine.request(ordinaryUpdate).assistants.single().expression)
            val roster = engine.request(device.copy(action = "list"))
            assertNull(roster.portrait)
            assertEquals(FriendExpression(voice = expression.voice), roster.assistants.single { it.id == a.assistantId }.expression)
            val detail = engine.request(a.copy(action = HOST_PRIVATE_MEMORY_READ, privateMemory = HostPrivateMemoryRequest(HostPrivateMemoryOperation.PERSONA)))
            assertNull(detail.portrait)
            assertEquals(expression, detail.assistants.single().expression)
        }
        ServerStore(root).use { store ->
            val engine = ServerEngine(store, backgroundScope, noModel)
            val read = read(a, ref)
            val first = engine.request(read).portrait!!.bytes()!!
            val second = engine.request(read.copy(portrait = read.portrait!!.copy(offset = first.size))).portrait!!.bytes()!!
            assertArrayEquals(bytes, first + second)
            assertArrayEquals(bytes, store.readPortrait(a.assistantId, ref))
            assertEquals("INVALID_UPLOAD", engine.request(b.copy(action = HostPortraitActions.SAVE, revision = 1,
                persona = HostPersonaUpdate("Friend", "", "", expression))).error)
            val removed = engine.request(a.copy(action = HostPortraitActions.SAVE, revision = 3,
                persona = HostPersonaUpdate("Renamed", "", "", expression.copy(portraits = emptyList())))).assistants.single()
            assertEquals(ApprovalMode.AUTO, removed.mode)
            assertEquals(a.modelId, removed.modelId)
            assertEquals("FILE_UNAVAILABLE", engine.request(read).error)
            store.readHistory { assertEquals(emptyList<String>(), query("SELECT id FROM friend_portrait") { it.getString(1) }) }
            val new = b.copy(action = HostPortraitActions.STAGE, revision = 1, runId = uuid(), portrait = block(ref, bytes, 0))
            assertTrue(engine.request(new).ok)
            assertTrue(engine.request(new.copy(portrait = block(ref, bytes, HostPortraitChunk.BYTES))).ok)
            assertTrue(engine.request(new.copy(action = HostPortraitActions.SAVE, portrait = null,
                persona = HostPersonaUpdate("Friend", "", "", expression))).ok)
            assertTrue(engine.request(b.copy(action = "delete")).ok)
            assertThrows(IOException::class.java) { store.readPortrait(b.assistantId, ref) }
            store.readHistory { assertEquals(emptyList<String>(), query("SELECT id FROM friend_portrait") { it.getString(1) }) }
        }
    }

    @Test fun `reject damaged incomplete and stale replacement without touching the old portrait`() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val engine = ServerEngine(store, backgroundScope, noModel)
            val a = create(engine, pair(engine))
            val old = picture(1)
            val oldRef = PortraitRef.from(old)
            val expression = FriendExpression(portraits = listOf(oldRef))
            store.edit(store.assistants().single().copy(expression = expression), mapOf(oldRef to old))
            // Reload the lane from the durable profile before exercising the edit protocol.
            val server = ServerEngine(store, backgroundScope, noModel)
            val fresh = picture(2)
            val ref = PortraitRef.from(fresh)
            val draft = a.copy(action = HostPortraitActions.STAGE, revision = 1, runId = uuid())
            val save = draft.copy(action = HostPortraitActions.SAVE,
                persona = HostPersonaUpdate("Next", "", "", expression.copy(portraits = listOf(ref))))
            assertTrue(server.request(draft.copy(portrait = block(ref, fresh, 0))).ok)
            assertEquals("INVALID_UPLOAD", server.request(save).error)
            assertEquals("INVALID_UPLOAD", server.request(draft.copy(portrait = block(ref, fresh, HostPortraitChunk.BYTES))).error)
            assertTrue(server.request(draft.copy(portrait = block(ref, fresh, 0))).ok)
            val damaged = fresh.copyOf().also { it[it.lastIndex] = 99 }
            assertEquals("INVALID_UPLOAD", server.request(draft.copy(portrait = block(ref, damaged, HostPortraitChunk.BYTES))).error)
            assertTrue(server.request(draft.copy(portrait = block(ref, fresh, 0))).ok)
            assertTrue(server.request(draft.copy(portrait = block(ref, fresh, HostPortraitChunk.BYTES))).ok)
            assertTrue(server.request(a.copy(action = "update", name = "New name", revision = 1)).ok)
            assertEquals("STALE", server.request(save).error)
            assertArrayEquals(old, store.readPortrait(a.assistantId, oldRef))
            assertThrows(IOException::class.java) { store.readPortrait(a.assistantId, ref) }
        }
    }

    @Test fun `database failure rolls back new portrait and preserves existing profile`() {
        val root = folder.newFolder().toPath()
        ServerStore(root).use { store ->
            val original = HostAssistant(uuid(), "Friend", "model")
            val old = picture(1)
            val oldRef = PortraitRef.from(old)
            val before = original.copy(expression = FriendExpression(portraits = listOf(oldRef)))
            assertTrue(store.create(original))
            store.edit(before, mapOf(oldRef to old))
            val nextBytes = picture(2)
            val nextRef = PortraitRef.from(nextBytes)
            val next = before.copy(revision = 1, expression = FriendExpression(portraits = listOf(nextRef)))
            store.writeHistory {
                createStatement().use { it.execute("""CREATE TRIGGER fail_profile_edit BEFORE UPDATE OF profile ON assistants
                    BEGIN SELECT RAISE(ABORT,'write failed'); END""") }
            }
            assertThrows(java.sql.SQLException::class.java) { store.edit(next, mapOf(nextRef to nextBytes)) }
            assertEquals(before, store.assistants().single())
            assertArrayEquals(old, store.readPortrait(before.id, oldRef))
            store.readHistory {
                assertEquals(listOf(oldRef.id), query("SELECT id FROM friend_portrait") { it.getString(1) })
            }
        }
    }

    @Test fun `abandoned drafts expire without publishing`() {
        var clock = 0L
        val stages = ServerPortraitStages { clock }
        val owner = uuid()
        val transfer = uuid()
        val bytes = picture(1)
        val ref = PortraitRef.from(bytes)
        assertTrue(stages.append(owner, transfer, 1, block(ref, bytes, 0)))
        clock += 120_000_000_000L
        assertFalse(stages.append(owner, transfer, 1, block(ref, bytes, HostPortraitChunk.BYTES)))
        assertNull(stages.take(owner, transfer, 1))
    }

    private val noModel = object : LlmAdapter {
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult = error("No inference for profile edits")
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
    }

    private suspend fun pair(engine: ServerEngine): HostRequest {
        val device = HostRequest("pair", engine.request(HostRequest("ping")).serverId, uuid())
        assertTrue(engine.request(device).ok)
        val provider = ProviderProfile(id = "p", name = "Test", apiKey = "test", models = listOf(ProviderModel(id = "m", modelId = "test")))
        assertTrue(engine.request(device.copy(action = "sync", itemId = provider.id, provider = provider, revision = 1)).ok)
        return device
    }

    private suspend fun create(engine: ServerEngine, device: HostRequest): HostRequest =
        device.copy(action = "create", assistantId = uuid(), name = "Friend", modelId = "m").also { assertTrue(engine.request(it).ok) }

    private fun read(owner: HostRequest, ref: PortraitRef) = owner.copy(action = HostPortraitActions.READ, portrait = HostPortraitChunk(ref, 0))
    private fun picture(marker: Byte) = ByteArray(HostPortraitChunk.BYTES + 17) { marker }.also {
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()).copyInto(it)
    }
    private fun block(ref: PortraitRef, bytes: ByteArray, offset: Int) = HostPortraitChunk(ref, offset,
        Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, minOf(offset + HostPortraitChunk.BYTES, bytes.size))))
    private fun uuid() = UUID.randomUUID().toString()
}
