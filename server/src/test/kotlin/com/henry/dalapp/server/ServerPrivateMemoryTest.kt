package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class ServerPrivateMemoryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun pairedEditorKeepsAssistantPrivateFilesSeparateFromSiblingWorkspaceAndSharedReplica() = runTest {
        ServerStore(folder.newFolder().toPath()).use { store ->
            val adapter = object : LlmAdapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult =
                    error("Editing memory does not run the model")
                override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            }
            val server = ServerEngine(store, backgroundScope, adapter)
            val serverId = server.request(HostRequest("ping")).serverId
            val base = HostRequest("pair", serverId, UUID.randomUUID().toString())
            assertTrue(server.request(base).ok)
            val model = ProviderModel(id = "model", modelId = "test")
            val service = ProviderProfile(id = "p", name = "Test", apiKey = "test", models = listOf(model))
            assertTrue(server.request(base.copy(action = "sync", itemId = service.id, revision = 1, provider = service)).ok)
            suspend fun assistant(name: String): HostRequest = base.copy(action = "create", assistantId = UUID.randomUUID().toString(),
                name = name, modelId = model.id, identity = "Only $name", soul = "Private $name").also { assertTrue(server.request(it).ok) }
            assertTrue(server.request(base.copy(action = "user", revision = 1, text = "owner-profile-only")).ok)
            val a = assistant("A")
            val b = assistant("B")
            fun request(owner: HostRequest, op: HostPrivateMemoryOperation, path: String? = null, content: String? = null,
                        original: String? = null, query: String = "", after: String? = null) = owner.copy(
                action = if (op in setOf(HostPrivateMemoryOperation.SAVE, HostPrivateMemoryOperation.DELETE)) HOST_PRIVATE_MEMORY_WRITE else HOST_PRIVATE_MEMORY_READ,
                privateMemory = HostPrivateMemoryRequest(op, query, after, path, original, content),
            )
            val list = HostPrivateMemoryOperation.LIST
            val open = HostPrivateMemoryOperation.OPEN
            val save = HostPrivateMemoryOperation.SAVE
            val delete = HostPrivateMemoryOperation.DELETE
            val persona = HostPrivateMemoryOperation.PERSONA
            val path = "notes/preference.md"
            val text = "# User notes\n\nApple tree is private."
            assertEquals("AUTH", server.request(request(a, save, path, text).copy(token = UUID.randomUUID().toString())).error)
            val replicaBefore = store.replica()
            assertTrue(server.request(request(a, save, path, text)).ok)
            assertEquals(replicaBefore, store.replica())
            assertEquals("INVALID", server.request(request(a, list).copy(action = "memoryPull", revision = 1)).error)
            val aProfile = server.request(request(a, persona))
            assertEquals("Only A", aProfile.assistants.single().identity)
            assertFalse(HostWire.json.encodeToString(HostReply.serializer(), aProfile).contains("owner-profile-only"))
            assertEquals("owner-profile-only", store.config().user)
            assertEquals("Only B", server.request(request(b, persona)).assistants.single().identity)
            assertTrue(server.request(request(b, list, query = "Apple tree")).privateMemory!!.entries.isEmpty())
            assertEquals("NOT_FOUND", server.request(request(b, open, path)).error)
            assertEquals("INVALID", server.request(request(a, open, "../workspace/report.md")).error)
            assertEquals("INVALID", server.request(request(a, save, path, "changed").copy(action = HOST_PRIVATE_MEMORY_READ)).error)
            assertEquals("STALE", server.request(request(a, save, path, "changed", "stale")).error)
            assertEquals(text, server.request(request(a, open, path)).privateMemory!!.document)
            assertEquals(path, server.request(request(a, list, query = "APPLE TREE")).privateMemory!!.entries.single().path)

            // Changes from model tools and the editor share the same CAS boundary.
            val (_, personal) = store.files.memory(a.assistantId)
            assertTrue(personal.editDocument(path, "model changed") { it == text })
            assertEquals("STALE", server.request(request(a, delete, path, original = text)).error)
            assertTrue(server.request(request(a, delete, path, original = "model changed")).ok)
            assertEquals("NOT_FOUND", server.request(request(a, open, path)).error)

            repeat(25) { index ->
                assertTrue(personal.editDocument("doc-${index.toString().padStart(2, '0')}.md", if (index == 24) "found later" else "note") { it == null })
            }
            val first = server.request(request(a, list, query = "found later")).privateMemory!!
            assertTrue(first.entries.isEmpty())
            assertNotNull(first.next)
            val second = server.request(request(a, list, query = "found later", after = first.next)).privateMemory!!
            assertEquals(listOf("doc-24.md"), second.entries.map { it.path })
            assertNull(second.next)
        }
    }
}
