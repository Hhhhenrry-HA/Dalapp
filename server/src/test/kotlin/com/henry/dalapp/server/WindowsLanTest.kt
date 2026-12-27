package com.henry.dalapp.server

import com.henry.dalapp.agent.*
import com.henry.dalapp.env.DalappLanHost
import com.henry.dalapp.env.DalappRpcConnection
import com.henry.dalapp.env.LanIdentityChanged
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit.SECONDS

/** Real JSSE sockets and real Windows user protection; the only socket ever bound here is loopback. */
class WindowsLanTest {
    @get:Rule val folder = TemporaryFolder()
    private val address = "192.168.44.77"
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) as Inet4Address
    private var now = 0L
    private val token = UUID.randomUUID().toString()
    private val model = ProviderModel(id = "model", modelId = "test")
    private val provider = ProviderProfile(id = "provider", name = "Fixture", apiKey = "dummy", models = listOf(model))

    private suspend fun host(root: Path, selected: () -> String? = { address }, block: suspend (ServerEngine) -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        ServerStore(root).use { store ->
            val enumerated = CompletableDeferred<Unit>()
            val lan = WindowsLan(root, { enumerated.complete(Unit); selected()?.let { it to loopback } }, { now })
            val engine = ServerEngine(store, scope, object : LlmAdapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit) = error("No model calls")
                override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
            }, phones = lan)
            try {
                lan.start(scope, engine)
                if (engine.paired) {
                    // A restored listener binds asynchronously. pairing() takes the same monitor as
                    // enumeration and bind, so the first test connection cannot race startup.
                    withTimeout(5_000) { enumerated.await() }
                    assertTrue(address in engine.page().addresses)
                }
                block(engine)
            } finally {
                lan.close()
                scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    private suspend fun ServerEngine.page(select: String = "") = checkNotNull(request(
        HostRequest(LOCAL_PAIRING, serverId, text = select), HostPeer.LOCAL_WINDOWS_USER).localPairing)
    private suspend fun ServerEngine.issue() = LanInvite.parse(checkNotNull(page(address).invite))
    private fun phone(invite: LanInvite, pin: String = invite.fingerprint) = DalappLanHost(loopback.hostAddress, invite.port, pin).openRpc()
    private suspend fun DalappRpcConnection.send(request: HostRequest): HostReply =
        HostWire.json.decodeFromJsonElement(rpc(HostWire.json.encodeToJsonElement(request).jsonObject, 5_000))
    private suspend fun exchange(invite: LanInvite, request: HostRequest): HostReply = phone(invite).use { client ->
        assertEquals(invite.serverId, client.send(HostRequest("ping")).serverId)
        client.send(request)
    }

    @Test(timeout = 40_000) fun `pinned code gates registration and lost ack reconciles after restart`() = runBlocking {
        assumeTrue(windowsHost)
        val root = privateDirectory(folder.root.toPath().toRealPath().resolve("data"))
        lateinit var invite: LanInvite
        val assistant = UUID.randomUUID().toString()
        host(root) { engine ->
            assertNull(engine.page().invite)
            val expired = engine.issue()
            now += SECONDS.toNanos(121)
            assertEquals("PAIR_CODE", exchange(expired, expired.pair(token)).error)
            val dismissed = engine.issue()
            fun dismiss(code: String) = HostRequest(LOCAL_PAIRING, engine.serverId, itemId = code)
            val pipe = HostPeer.LOCAL_WINDOWS_USER
            assertNull(engine.request(dismiss(dismissed.code), pipe).localPairing!!.invite)
            val old = engine.issue()
            invite = engine.issue()
            assertEquals(invite.encode(), engine.request(dismiss(old.code), pipe).localPairing!!.invite)
            assertEquals("PAIR_CODE", exchange(invite, dismissed.pair(token)).error)
            assertEquals("PAIR_CODE", exchange(old, old.pair(token)).error)
            assertEquals("PAIR_CODE", exchange(invite, HostRequest("pair", invite.serverId, token)).error)
            assertFalse(exchange(invite, HostRequest(LOCAL_PAIRING, invite.serverId, token, text = address)).ok)
            assertFalse(engine.paired)
            val mismatch = phone(invite, "0".repeat(64)).use { wrong ->
                runCatching { wrong.send(invite.pair(token)) }.exceptionOrNull()
            }
            assertTrue(mismatch.toString(), mismatch is LanIdentityChanged)
            assertFalse(engine.paired)
            // Deliberately discard the first success. Only the original credential can recover.
            exchange(invite, invite.pair(token))
            assertTrue(engine.page().paired)
            assertNull(engine.page(address).invite)
            assertEquals("AUTH", exchange(invite, invite.pair(UUID.randomUUID().toString())).error)
        }
        host(root) { restarted ->
            assertTrue(restarted.page().paired)
            val request = HostRequest("pair", invite.serverId, token)
            phone(invite).use { client ->
                assertEquals(invite.serverId, client.send(HostRequest("ping")).serverId)
                assertTrue(client.send(request).ok)
                assertFalse(client.send(request.copy(action = LOCAL_PAIRING)).ok)
                val sync = request.copy(action = "sync", itemId = provider.id, provider = provider, revision = 1)
                assertEquals(1L, client.send(sync).revision)
                assertTrue(client.send(request.copy(action = "create", assistantId = assistant, name = "小林", modelId = model.id)).ok)
                assertEquals(2L, client.send(sync.copy(revision = 2, provider = null)).revision)
                assertEquals("STALE", client.send(sync).error)
                assertEquals(assistant, client.send(request.copy(action = "list")).assistants.single().id)
            }
            assertEquals(assistant, restarted.request(HostRequest("list", invite.serverId), HostPeer.LOCAL_WINDOWS_USER).assistants.single().id)
        }
    }

    @Test(timeout = 40_000) fun `losing the selected address retires the code before a new one can be issued`() = runBlocking {
        assumeTrue(windowsHost)
        val root = privateDirectory(folder.root.toPath().toRealPath().resolve("switch"))
        val selected = java.util.concurrent.atomic.AtomicReference<String?>(address)
        host(root, selected::get) { engine ->
            val old = engine.issue()
            val next = "10.0.0.35"
            selected.set(next)
            // Simulate a request on an already accepted connection, before the next window poll.
            assertEquals("PAIR_CODE", engine.request(old.pair(token), HostPeer.LAN_PHONE).error)
            val stale = engine.page(address)
            assertEquals(listOf(next), stale.addresses)
            assertNull(stale.invite)
            val replacement = LanInvite.parse(checkNotNull(engine.page(next).invite))
            assertEquals(next, replacement.address)
            assertEquals(old.fingerprint, replacement.fingerprint)
            assertNotEquals(old.code, replacement.code)
            selected.set(null)
            assertTrue(engine.page().addresses.isEmpty())
            selected.set(address)
            assertNull(engine.page().invite)
            val restored = engine.issue()
            assertEquals("PAIR_CODE", exchange(restored, replacement.pair(token)).error)
            assertTrue(exchange(restored, restored.pair(token)).ok)
        }
    }

    @Test(timeout = 40_000) fun `unpair retires the live manager and waits for a fresh local scan without restarting`() = runBlocking {
        assumeTrue(windowsHost)
        val root = privateDirectory(folder.root.toPath().toRealPath().resolve("unpair"))
        host(root) { engine ->
            val original = engine.issue()
            phone(original).use { client ->
                assertEquals(engine.serverId, client.send(HostRequest("ping")).serverId)
                assertTrue(client.send(original.pair(token)).ok)
                assertTrue(client.send(HostRequest(HOST_UNPAIR, engine.serverId, token)).ok)
                assertEquals("AUTH", client.send(HostRequest("list", engine.serverId, token)).error)
            }
            val waiting = engine.page()
            assertFalse(waiting.paired)
            assertNull(waiting.invite)
            val fresh = engine.issue()
            assertEquals("PAIR_CODE", exchange(fresh, original.pair(token)).error)
            assertTrue(exchange(fresh, fresh.pair(UUID.randomUUID().toString())).ok)
            assertTrue(engine.page().paired)
        }
    }

    @Test(timeout = 40_000) fun `manager can revoke a separate key on a live pinned connection without changing pairing`() = runBlocking {
        assumeTrue(windowsHost)
        val root = privateDirectory(folder.root.toPath().toRealPath().resolve("family"))
        val key = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val owner = UUID.randomUUID().toString()
        lateinit var invite: LanInvite
        lateinit var grant: ClientGrant
        host(root) { engine ->
            invite = engine.issue()
            val manager = HostRequest("pair", engine.serverId, token)
            assertTrue(exchange(invite, invite.pair(token)).ok)
            assertTrue(exchange(invite, manager.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
            assertTrue(exchange(invite, manager.copy(action = "create", assistantId = owner, modelId = model.id, name = "A")).ok)
            val ticket = exchange(invite, manager.copy(action = ClientActions.INVITE)).clientDirectory!!.invitation!!
            val application = ClientIdentity.join(invite.serverId, ticket, "Second device", key.public, key.private)
            val parsed = FamilyInvite.parse(FamilyInvite(FamilyEndpoint(address, invite.port, invite.serverId, invite.fingerprint), ticket).encode())
            val family = FamilySession(parsed.endpoint.serverId, parsed.invitation.id, key) { phone(invite, parsed.endpoint.fingerprint) }
            assertEquals(HostReply(true, serverId = invite.serverId), family.join(parsed.invitation, "Second device"))
            val list = HostRequest("list")
            assertEquals("AUTH", family.request(list).error)
            val applicant = exchange(invite, manager.copy(action = ClientActions.DIRECTORY)).clientDirectory!!.applicant!!
            grant = ClientGrant(ticket.id, applicant.name, ClientIdentity.fingerprint(engine.serverId, ticket.id, application.text),
                mapOf(owner to ClientRights()))
            assertEquals(grant, exchange(invite, manager.copy(action = ClientActions.CONFIRM, clientGrant = grant)).clientDirectory!!.clients.single())
            assertEquals("AUTH", exchange(invite, application).error)
            assertEquals(clientCheckCode(applicant.fingerprint), family.checkCode)
            family.use { reader ->
                val roster = reader.request(list)
                assertEquals(owner, roster.assistants.single().id)
                assertEquals(grant, roster.clientGrant)
                assertNull(roster.clientDirectory)
                assertTrue(roster.desktopServices!!.models.isEmpty())
                assertTrue(runCatching { reader.request(HostRequest(ClientActions.INVITE)) }.exceptionOrNull() is IllegalArgumentException)
                val rawClient = ClientConnection(engine.serverId, ticket.id, key.private) { exchange(invite, it) }
                assertEquals("FORBIDDEN", rawClient.request(HostRequest(ClientActions.INVITE)).error)
                assertEquals(owner, reader.request(HostRequest("chat", assistantId = owner)).assistants.single().id)
                val wrong = FamilySession(UUID.randomUUID().toString(), ticket.id, key) { phone(invite) }
                wrong.use { assertTrue(runCatching { it.request(list) }.exceptionOrNull() is LanIdentityChanged) }
                assertTrue(exchange(invite, manager.copy(action = ClientActions.REVOKE, itemId = ticket.id)).ok)
                assertEquals("AUTH", reader.request(list).error)
            }
        }
        host(root) { engine ->
            val admin = HostRequest("list", engine.serverId, token)
            assertEquals(owner, exchange(invite, admin).assistants.single().id)
            assertEquals("AUTH", ClientConnection(engine.serverId, grant.id, key.private) { exchange(invite, it) }
                .request(HostRequest("list")).error)
            val ticket = exchange(invite, admin.copy(action = ClientActions.INVITE)).clientDirectory!!.invitation!!
            val application = ClientIdentity.join(engine.serverId, ticket, grant.name, key.public, key.private)
            assertTrue(exchange(invite, application).ok)
            val recycled = grant.copy(id = ticket.id, fingerprint = ClientIdentity.fingerprint(engine.serverId, ticket.id, application.text))
            assertEquals("STALE", exchange(invite, admin.copy(action = ClientActions.CONFIRM, clientGrant = recycled)).error)
        }
    }

    @Test(timeout = 40_000) fun `usage key saved before joining reopens original chat after both processes restart`() = runBlocking {
        assumeTrue(windowsHost)
        val parent = folder.root.toPath().toRealPath()
        val root = privateDirectory(parent.resolve("host"))
        val keyDir = parent.resolve("desktop")
        val owner = UUID.randomUUID().toString()
        lateinit var original: LanInvite
        host(root) { engine ->
            original = engine.issue()
            val manager = HostRequest("pair", engine.serverId, token)
            assertTrue(exchange(original, original.pair(token)).ok)
            assertTrue(exchange(original, manager.copy(action = "sync", itemId = provider.id, revision = 1, provider = provider)).ok)
            assertTrue(exchange(original, manager.copy(action = "create", assistantId = owner, name = "Home", modelId = model.id)).ok)
            val invitation = exchange(original, manager.copy(action = ClientActions.INVITE)).clientDirectory!!.invitation!!
            val endpoint = FamilyEndpoint(original.address, original.port, original.serverId, original.fingerprint)
            val row = WindowsClientKeys(keyDir).create(endpoint, invitation.id, "Home")
            val session = FamilySession(endpoint.serverId, row.clientId, row.key) { phone(original) }
            session.use { it.join(invitation, "Desk") } // Lose the JOIN receipt before reading the grant.
            val claim = exchange(original, manager.copy(action = ClientActions.DIRECTORY)).clientDirectory!!.applicant!!
            assertEquals(session.checkCode, clientCheckCode(claim.fingerprint))
            val accepted = ClientGrant(claim.id, claim.name, claim.fingerprint, mapOf(owner to ClientRights(send = true)))
            assertTrue(exchange(original, manager.copy(action = ClientActions.CONFIRM, clientGrant = accepted)).ok)
        }
        host(root) { engine ->
            val store = WindowsClientKeys(keyDir)
            val saved = store.load().single()
            assertFalse(saved.confirmed)
            FamilySession(saved.endpoint.serverId, saved.clientId, saved.key) { phone(original, saved.endpoint.fingerprint) }.use { session ->
                val list = session.request(HostRequest("list"))
                assertEquals(owner, list.assistants.single().id)
                store.confirm(engine.serverId, saved.clientId)
                val chat = HostRequest("chat", assistantId = owner)
                val page = session.request(chat)
                assertTrue(page.ok)
                val pages = HostedChatPages().acceptTail(page, owner, latest = true)
                val poll = pages.tailRequest(chat, latest = false, subscribe = true).copy(waitMillis = 100)
                assertTrue(session.request(poll).ok)
                val originalChat = exchange(original, chat.copy(serverId = engine.serverId, token = token))
                assertEquals(originalChat.history?.epoch, pages.epoch)
                assertEquals("FORBIDDEN", session.request(HostRequest("stop", assistantId = owner, runId = UUID.randomUUID().toString())).error)
                assertTrue(store.load().single().confirmed)
                val revoke = HostRequest(ClientActions.REVOKE, engine.serverId, token, itemId = saved.clientId)
                assertTrue(exchange(original, revoke).ok)
                assertEquals("AUTH", session.request(chat).error)
            }
            store.remove(engine.serverId, saved.clientId)
            assertTrue(store.load().isEmpty())
            assertEquals(owner, exchange(original, HostRequest("list", engine.serverId, token)).assistants.single().id)
        }
    }

    @Test fun `scanning accepts only the canonical private numeric address and never logs the code`() {
        val invite = LanInvite(address, 45555, UUID.randomUUID().toString(), "d".repeat(64), token)
        val raw = invite.encode()
        assertEquals(raw, LanInvite.parse(raw).encode())
        assertFalse(invite.toString().contains(token))
        for (replacement in listOf("127.0.0.1", "192.168.044.77", "example.com", "8.8.8.8", "192.168.44.77@host")) {
            assertThrows(IllegalArgumentException::class.java) { LanInvite.parse(raw.replace(address, replacement)) }
        }
        assertThrows(IllegalArgumentException::class.java) { LanInvite.parse("$raw/extra") }
    }
}
