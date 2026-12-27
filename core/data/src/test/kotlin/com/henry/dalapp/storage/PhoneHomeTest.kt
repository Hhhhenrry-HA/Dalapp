package com.henry.dalapp.storage

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.UUID

/** Real Room private journal and client signatures. Substitute only the model turn and Android
 * key vault; a request never selects the phone's visible chat or consumes its unsent editor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhoneHomeTest {
    private fun id() = UUID.randomUUID().toString()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = context.cacheDir.resolve(id()).apply { mkdirs() }
    private val db = memoryDatabases(context)
    private val repo = DalappRepository(db, AssistantDirectories(root.resolve("assistants"), db.main.memoryDao()),
        root.resolve("skills"), AppPreferencesStore(PreferenceDataStoreFactory.create(scope = scope) { root.resolve("prefs.preferences_pb") },
        ProviderPreferences(encrypt = { it }, decrypt = { it })), AttachmentStore(root.resolve("attachments")))
    private val provider = ProviderProfile(name = "private-provider", baseUrl = "https://fixture.invalid/private",
        models = listOf(ProviderModel(modelId = "sample"), ProviderModel(modelId = "not-shared")))
    private val preset = provider.models.first().id
    private lateinit var owner: String
    private lateinit var other: String
    private var generation = 0
    private var beforeCommit: suspend () -> Unit = {}
    private val progress = MutableStateFlow<PhoneProgress?>(null)
    private val turns = object : PhoneTurns {
        override fun live(owner: String, client: String, decisions: Boolean) = progress
        override suspend fun control(client: String, request: HostRequest): HostReply = error("No remote controls granted")
        override suspend fun send(question: PhoneQuestion): HostReply {
            assertEquals(owner, question.owner.id)
            assertTrue(question.checkAccess().ok)
            val tail = repo.getMessages(owner).lastOrNull()?.id
            beforeCommit()
            val result = question.commit(question.message, tail, checkpoint = null)
            if (result.ok) {
                generation++
                repo.commitReply(owner, AgentMessage(role = MessageRole.ASSISTANT, content = "reply-$generation"))
            }
            return result
        }
    }
    private fun open(): PhoneAccess {
        val registry = PhoneRegistry.open(root, { "test:$it" }, { it.removePrefix("test:") })
        return PhoneAccess(registry, repo::phoneResidents, PhoneChats(repo, turns)::request)
    }
    private lateinit var home: PhoneAccess
    private suspend fun setup() {
        other = repo.ensureAssistant()
        owner = repo.createAssistant("Ada", "hidden-profile", "hidden-soul")
        repo.saveProviderProfile(provider)
        repo.saveQuestion(owner, AgentMessage(role = MessageRole.USER, content = "existing"), preset)
        repo.commitReply(owner, AgentMessage(role = MessageRole.ASSISTANT, content = "before", providerPayloadJson = "do-not-export"))
        repo.saveDraft(LocalDraft(owner, "phone only", emptyList()))
        home = open()
    }
    @After fun close() { scope.cancel(); db.close() }

    private inner class Device(val key: KeyPair, val client: String) {
        private val connection = ClientConnection(home.home, client, key.private) { home.dispatch(it) }
        suspend fun call(request: HostRequest) = connection.request(request)
        suspend fun send(text: String): HostRequest {
            val list = call(HostRequest("list"))
            val model = list.desktopServices!!.models.single()
            val page = call(HostRequest("chat", assistantId = owner))
            val friend = page.assistants.single()
            return HostRequest("send", assistantId = owner, runId = id(), text = text, modelId = friend.modelId,
                modelGrant = model.grant, mode = friend.mode, revision = friend.revision,
                history = HostHistoryRequest(epoch = page.history!!.epoch), compaction = list.desktopServices?.compaction)
        }
    }
    private suspend fun enroll(write: Boolean, key: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()): Device {
        val offer = home.manage(ClientActions.INVITE).invitation!!
        val device = Device(key, offer.id)
        assertTrue(home.dispatch(ClientIdentity.join(home.home, offer, "Desktop", key.public, key.private)).ok)
        assertEquals("AUTH", device.call(HostRequest("list")).error)
        val who = home.manage(ClientActions.DIRECTORY).applicant!!
        val grant = ClientGrant(who.id, who.name, who.fingerprint, mapOf(owner to ClientRights(send = write)))
        if (write) {
            val forbidden = grant.copy(assistants = mapOf(owner to ClientRights(files = true)))
            assertTrue(runCatching { home.manage(ClientActions.CONFIRM, grant = forbidden) }.isFailure)
        }
        home.manage(ClientActions.CONFIRM, grant = grant)
        return device
    }

    @Test fun ownerModelSwitchChangesOnlyTheOriginalPhoneFriendAndNotTheGuestGrant() = runBlocking {
        setup()
        val guest = enroll(true)
        val chats = PhoneChats(repo, turns)
        val residents = repo.phoneResidents()
        val lease = PhoneLease(id(), residents.mapValues { ClientRights(send = true) }, residents.getValue(owner), null) { it() }
        val roster = chats.request(lease, HostRequest("list"))
        assertNull(roster.clientGrant)
        assertEquals(setOf(owner, other), roster.assistants.map { it.id }.toSet())
        val before = roster.assistants.single { it.id == owner }
        val next = roster.desktopServices!!.models.single { it.id != preset }
        val change = before.selectModelRequest(next.id, next.grant)
        assertEquals("FORBIDDEN", guest.call(change).error)
        val history = repo.getMessages(owner)
        val generation = com.henry.dalapp.session.GenerationState()
        val saved = chats.select(lease, change, generation).assistants.single()
        assertEquals(owner, saved.id)
        assertTrue(saved.revision > before.revision)
        assertEquals(next.id, saved.modelId)
        assertEquals("STALE", chats.select(lease, change, generation).error)
        assertEquals(next.id, repo.getConversation(owner)?.presetId)
        assertEquals(history, repo.getMessages(owner))
        assertEquals("phone only", repo.loadDrafts().single().text)
        val limited = guest.call(HostRequest("list"))
        assertEquals(owner, limited.assistants.single().id)
        assertEquals(next.id, limited.desktopServices!!.models.single().id)
    }

    @Test fun sameHistoryAndReceiptSurviveReopeningWithoutExportingPhoneConfiguration() = runBlocking {
        setup()
        val desk = enroll(true)
        val reader = enroll(false)
        val list = desk.call(HostRequest("list"))
        assertEquals(owner, list.assistants.single().id)
        assertEquals(preset, list.desktopServices!!.models.single().id)
        assertTrue(reader.call(HostRequest("list")).desktopServices!!.models.isEmpty())
        val chat = HostRequest("chat", assistantId = owner)
        assertEquals("FORBIDDEN", desk.call(chat.copy(assistantId = other)).error)
        assertEquals("FORBIDDEN", desk.call(HostRequest("sync")).error)
        assertEquals("AUTH", home.dispatch(HostRequest(ClientActions.INVITE, home.home)).error)
        val first = desk.call(chat)
        val pages = HostedChatPages().acceptTail(first, owner, true)
        assertEquals(listOf("existing", "before"), pages.history.map { it.row.content })
        val wire = HostWire.json.encodeToString(list) + HostWire.json.encodeToString(first)
        for (secret in listOf(provider.name, provider.baseUrl, "hidden-profile", "hidden-soul", "not-shared", "do-not-export", "phone only"))
            assertFalse(wire.contains(secret))
        val send = desk.send("continue")
        assertEquals("FORBIDDEN", reader.call(send).error)
        assertEquals("STALE", desk.call(send.copy(modelGrant = HostModelGrant("old", 1))).error)
        assertTrue(desk.call(send).ok)
        val tail = desk.call(pages.tailRequest(chat, latest = false, subscribe = true))
        val current = pages.acceptTail(tail, owner, false)
        assertEquals(repo.getMessages(owner).map { it.content }, current.history.map { it.row.content })
        assertEquals("phone only", repo.loadDrafts().single().text)
        val query = HostRequest("run", assistantId = owner, runId = send.runId)
        home.retire()
        home = open()
        assertEquals(send.runId, desk.call(query).run?.id)
        assertEquals("NOT_FOUND", reader.call(query).error)
        assertTrue(desk.call(send).ok)
        assertEquals("STALE", desk.call(send.copy(text = "no")).error)
        assertEquals(1, generation)
        assertEquals("CURSOR_INVALID", desk.call(current.tailRequest(chat, latest = false, subscribe = false)).error)
        val original = desk.call(chat)
        assertEquals(current.history.map { it.row }, original.messages)
        home.manage(ClientActions.REVOKE, desk.client)
        home.retire(); home = open()
        assertEquals("AUTH", desk.call(chat).error)
        assertTrue(runCatching { enroll(true, desk.key) }.isFailure)
        assertEquals(original.messages, reader.call(chat).messages)
    }

    @Test fun streamingOnlyProjectsTheVisibleAnswerAndDoesNotAdvanceOrDuplicateTheTail() = runBlocking {
        setup()
        val desk = enroll(false)
        val chat = HostRequest("chat", assistantId = owner)
        val original = HostedChatPages().acceptTail(desk.call(chat), owner, true)
        assertEquals("before", desk.call(HostRequest("list")).assistants.single().preview?.text)
        val run = HostRun(id(), "RUNNING")
        val draft = AgentMessage(role = MessageRole.ASSISTANT, content = "part", isStreaming = true, providerPayloadJson = "hidden")
        progress.value = PhoneProgress(run, draft)
        val first = desk.call(original.tailRequest(chat, false, true))
        assertEquals("part", first.draft?.content)
        assertNull(first.draft?.providerPayloadJson)
        assertTrue(first.messages.isEmpty())
        val pages = original.acceptTail(first, owner, false)
        assertEquals(original.last, pages.last)
        progress.value = PhoneProgress(run, draft.copy(content = "partial"))
        val changed = desk.call(pages.tailRequest(chat, false, true))
        assertNotEquals(first.changeToken, changed.changeToken)
        assertEquals("partial", changed.draft?.content)
        progress.value = PhoneProgress(run, draft.copy(privateToTurn = true))
        assertNull(desk.call(chat).draft)
        progress.value = PhoneProgress(run, draft)
        repo.commitReply(owner, draft.copy(isStreaming = false))
        val committed = desk.call(pages.tailRequest(chat, false, true))
        assertNull(committed.draft)
        assertEquals(first.draft?.id, committed.messages.single().id)
    }

    @Test fun windowsSessionRecoversLostReceiptOverPinnedTlsAndCannotFollowAReplacedResident() = runBlocking {
        setup()
        val tls = PhoneTestNetwork.tls(root)
        val loopback = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val keys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val offer = checkNotNull(home.manage(ClientActions.INVITE).invitation)
        val chat = HostRequest("chat", assistantId = owner)
        val runId = id()
        suspend fun connected(block: suspend (FamilySession) -> Unit) {
            java.net.ServerSocket(0, 8, loopback).use { server ->
                val transport = com.henry.dalapp.env.DalappLanHost(loopback.hostAddress, server.localPort, tls.fingerprint)
                val listener = PhoneLanListener(scope, server, tls.server, home.home, { it.isLoopbackAddress }, { true },
                    dispatch = { request ->
                        val reply = home.dispatch(request)
                        if (request.action == "send" && reply.ok) throw CancellationException("Lose receipt after commit")
                        reply
                    }, onFailure = { error("Unexpected listener failure") })
                listener.use {
                    listener.start()
                    FamilySession(home.home, offer.id, keys, transport::openRpc).use { block(it) }
                }
            }
        }
        connected { desk ->
            assertTrue(desk.join(offer, "Desktop").ok)
            val who = checkNotNull(home.manage(ClientActions.DIRECTORY).applicant)
            assertEquals(desk.checkCode, clientCheckCode(who.fingerprint))
            home.manage(ClientActions.CONFIRM, grant = ClientGrant(who.id, who.name, who.fingerprint, mapOf(owner to ClientRights(send = true))))
            val list = desk.request(HostRequest("list"))
            val model = list.desktopServices!!.models.single()
            val page = desk.request(chat)
            val person = page.assistants.single()
            val message = HostRequest("send", assistantId = owner, runId = runId, text = "over TLS", modelId = person.modelId,
                modelGrant = model.grant, mode = person.mode, revision = person.revision, history = HostHistoryRequest(epoch = page.history!!.epoch))
            assertNotNull(runCatching { desk.request(message) }.exceptionOrNull())
            assertEquals(1, generation)
        }
        home.retire(); home = open()
        connected { desk ->
            val receipt = desk.request(HostRequest("run", assistantId = owner, runId = runId))
            assertEquals(runId, receipt.run?.id)
            assertEquals(repo.getMessages(owner).map { it.content }, desk.request(chat).messages.map { it.content })
            val dao = db.main.assistantDao()
            dao.update(dao.find(owner)!!.copy(memoryKey = id()))
            assertTrue(desk.request(HostRequest("list")).assistants.isEmpty())
            assertEquals("NOT_FOUND", desk.request(chat).error)
            assertEquals(1, generation)
        }
    }

    @Test fun secondPhoneResumesItsOwnGrantAndDraftWithoutReplayingJoinOrLostSend() = runBlocking {
        setup()
        val tls = PhoneTestNetwork.tls(root)
        val loopback = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val offer = checkNotNull(home.manage(ClientActions.INVITE).invitation)
        val requests = java.util.concurrent.CopyOnWriteArrayList<HostRequest>()
        java.net.ServerSocket(0, 8, loopback).use { server ->
            val transport = com.henry.dalapp.env.DalappLanHost(loopback.hostAddress, server.localPort, tls.fingerprint)
            val listener = PhoneLanListener(scope, server, tls.server, home.home, { it.isLoopbackAddress }, { true },
                dispatch = { request ->
                    requests.add(request)
                    val reply = home.dispatch(request)
                    if (request.action in setOf(ClientActions.JOIN, "send") && reply.ok) throw CancellationException("Lost receipt")
                    reply
                }, onFailure = { error("Unexpected listener failure") })
            listener.use {
                listener.start()
                val folder = root.resolve("second-phone")
                fun client() = FamilyAccess(FamilyKeys(folder, { "test:$it" }, { it.removePrefix("test:") }), scope,
                    { System.nanoTime() / 1_000_000 }) { key ->
                    FamilySession(key.endpoint.serverId, key.clientId, key.key, transport::openRpc)
                }
                suspend fun FamilyAccess.online() = state.first { it.devices.single().status == FamilyStatus.ONLINE }.devices.single()
                val second = client()
                second.load()
                second.add(FamilyInvite(FamilyEndpoint("192.168.1.2", server.localPort, home.home, tls.fingerprint), offer),
                    "Original phone", "Other phone")
                assertTrue(second.state.value.devices.single().friends.isEmpty())
                val who = checkNotNull(home.manage(ClientActions.DIRECTORY).applicant)
                assertEquals(clientCheckCode(who.fingerprint), second.state.value.devices.single().checkCode)
                home.manage(ClientActions.CONFIRM, grant = ClientGrant(who.id, who.name, who.fingerprint,
                    mapOf(owner to ClientRights(send = true))))
                withTimeout(25_000) {
                    val restored = client()
                    restored.load()
                    val watch = launch { restored.watch(who.id) }
                    val snapshot = restored.online()
                    assertEquals(owner, snapshot.friends.single().id)
                    assertNull(snapshot.conversation(other))
                    val room = checkNotNull(snapshot.conversation(owner))
                    val follow = launch { room.follow() }
                    val original = room.state.first { it.verified }
                    assertEquals(listOf("existing", "before"), original.pages.history.map { it.row.content })
                    room.edit("continue here")
                    room.send()
                    assertTrue(room.state.value.pending)
                    val result = room.state.first { it.verified && !it.pending }
                    assertEquals("", result.draft)
                    assertEquals("reply-1", result.pages.history.last().row.content)
                    room.edit("second phone only")
                    follow.cancelAndJoin()
                    watch.cancelAndJoin()
                    val recheck = launch { restored.watch(who.id) }
                    assertSame(room, restored.online().conversation(owner))
                    assertEquals("second phone only", room.state.value.draft)
                    assertEquals("phone only", repo.loadDrafts().single().text)
                    home.manage(ClientActions.REVOKE, who.id)
                    recheck.join()
                    assertEquals(FamilyStatus.DENIED, restored.state.value.devices.single().status)
                    assertNull(restored.state.value.devices.single().conversation(owner))
                    assertEquals(FamilyThread(), room.state.value)
                    restored.remove(who.id)
                    assertTrue(restored.state.value.devices.isEmpty())
                }
                assertEquals(1, requests.count { it.action == ClientActions.JOIN })
                assertEquals(1, requests.count { it.action == "send" })
                assertTrue(requests.any { it.action == "run" && it.runId == requests.single { it.action == "send" }.runId })
                assertTrue(requests.all { it.token.isEmpty() && it.action !in ClientActions.management && it.action != "sync" })
                assertEquals(1, generation)
            }
        }
    }

    @Test fun changingTheModelOrClearingTheThreadWhilePreparingInvalidatesTheQuestion() = runBlocking {
        setup()
        val desk = enroll(true)
        val send = desk.send("not with a different service")
        beforeCommit = { repo.saveProviderProfile(provider.copy(baseUrl = "https://another.invalid")) }
        assertEquals("STALE", desk.call(send).error)
        assertEquals(2, repo.getMessages(owner).size)
        val next = desk.send("not after clearing")
        beforeCommit = { repo.clearPrivateHistory(owner, repo.getMessages(owner).last().id) }
        assertEquals("STALE", desk.call(next).error)
        assertTrue(repo.getMessages(owner).isEmpty())
        assertEquals("phone only", repo.loadDrafts().single().text)
        assertEquals(0, generation)
    }

    @Test fun revokeOrStopListeningWhilePreparingCannotCommitOrRepeat() = runBlocking {
        setup()
        for (stop in listOf(true, false)) {
            val desk = enroll(true)
            val send = desk.send("should not commit")
            val preparing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            beforeCommit = { preparing.complete(Unit); release.await() }
            val result = async { desk.call(send) }
            preparing.await()
            if (stop) home.retire() else home.manage(ClientActions.REVOKE, desk.client)
            release.complete(Unit)
            assertEquals("AUTH", result.await().error)
            home = open()
            if (stop) assertEquals("STALE", desk.call(send).error) else assertEquals("AUTH", desk.call(send).error)
        }
        assertEquals(0, generation)
        assertEquals(2, repo.getMessages(owner).size)
    }
}
