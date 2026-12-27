package com.henry.dalapp.desktop

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.awt.Container
import java.awt.event.ActionEvent
import java.io.IOException
import javax.swing.*

/** Identical ids, names, row positions and cursors make accidental global state observable. */
class FamilyDesktopTest {
    private val owner = HostAssistant("same-id", "Ada", "model", revision = 5)
    private val localModel = DesktopModel("model", "Local model", "Local", HostModelGrant("local", 1))
    private val remoteModel = localModel.copy(provider = "", grant = HostModelGrant("remote", 2))
    private val localServices = DesktopServices(listOf(localModel), HostCompaction(), 77, emptyList(), 0, 0)
    private val remoteServices = localServices.copy(models = listOf(remoteModel), userGrant = null)
    private val grant = ClientGrant("key", "desk", "fixture", mapOf(owner.id to ClientRights(send = true)))
    private val remote = HostReply(true, serverId = "other", changeToken = "same", desktopServices = remoteServices,
        assistants = listOf(owner), clientGrant = grant)
    private val local = remote.copy(serverId = "local", desktopServices = localServices, clientGrant = null)
    private fun page(req: HostRequest, source: HostReply, run: HostRun? = null): HostReply {
        val first = req.after == null
        return HostReply(true, serverId = source.serverId, assistants = listOf(owner.copy(active = run)),
            changeToken = "same", history = HostHistoryReply("epoch-${source.serverId}"),
            messages = if (first) listOf(AgentMessage("same-row", MessageRole.ASSISTANT, content = source.serverId)) else emptyList(),
            firstSequence = if (first) 1 else 0, lastSequence = if (first) 1 else 0)
    }

    private fun children(root: Container): List<Container> = root.components.filterIsInstance<Container>().flatMap { listOf(it) + children(it) }

    @Test(timeout = 15_000) fun `same id across two homes keeps draft transcript service and lost send reconciliation on original home`() = runBlocking {
        withContext(WindowDispatcher) {
            val scope = CoroutineScope(WindowDispatcher + SupervisorJob())
            val localReady = CompletableDeferred<Unit>()
            val remoteReady = CompletableDeferred<Unit>()
            val sendChecked = CompletableDeferred<Unit>()
            val localRequests = mutableListOf<HostRequest>()
            val remoteRequests = mutableListOf<HostRequest>()
            var admitted: HostRun? = null
            var denied = false
            val route = DesktopHome(remote.serverId, "office", { req ->
                remoteRequests.add(req)
                when (req.action) {
                    "list" -> if (denied) HostReply(false, "AUTH") else remote
                    "chat" -> page(req, remote, admitted).also { remoteReady.complete(Unit) }
                    "send" -> { admitted = HostRun(req.runId, "RUNNING"); throw IOException() }
                    "run" -> HostReply(true, run = admitted).also { sendChecked.complete(Unit) }
                    else -> error("unexpected request")
                }
            }, grant.id)
            val messages = Messages(scope, { req ->
                localRequests.add(req)
                when (req.action) {
                    "list" -> local
                    "chat" -> page(req, local).also { localReady.complete(Unit) }
                    else -> error("unexpected local mutation")
                }
            }, false, {}, null)
            fun entries() = children(messages).filterIsInstance<JButton>().filter {
                it.accessibleContext.accessibleName?.contains(owner.name) == true
            }
            fun selectRemote(yes: Boolean) = entries().single { it.accessibleContext.accessibleName.contains(route.device) == yes }.doClick(0)
            try {
                messages.start(); localReady.await(); yield()
                val editor = children(messages).filterIsInstance<JTextArea>().single { it.isEditable }
                val chat = children(messages).filterIsInstance<JTextPane>().single()
                editor.text = "private draft"
                messages.attach(route); yield()
                assertEquals(2, entries().size)
                assertTrue(chat.text.contains(local.serverId))
                selectRemote(true); remoteReady.await(); yield()
                assertEquals("", editor.text)
                assertTrue(chat.text.contains(remote.serverId))
                assertFalse(chat.text.contains(local.serverId))
                editor.text = "to office"
                selectRemote(false); yield()
                assertEquals("private draft", editor.text)
                selectRemote(true); yield()
                assertEquals("to office", editor.text)
                val enter = editor.inputMap.get(KeyStroke.getKeyStroke("ctrl ENTER"))
                editor.actionMap[enter].actionPerformed(ActionEvent(editor, 0, ""))
                sendChecked.await(); yield()
                val send = remoteRequests.single { it.action == "send" }
                assertTrue(grant.permits(send))
                assertEquals("to office", send.text)
                assertEquals(remoteModel.grant, send.modelGrant)
                assertEquals("epoch-${remote.serverId}", send.history?.epoch)
                assertEquals(send.runId, remoteRequests.single { it.action == "run" }.runId)
                assertTrue(localRequests.all { it.action in setOf("list", "chat") })
                denied = true
                messages.attach(route); yield()
                assertEquals(HomeState.DENIED, route.state)
                assertEquals(1, entries().size)
                assertEquals("", chat.text)
                assertEquals("", editor.text)
                selectRemote(false); yield()
                assertEquals("private draft", editor.text)
            } finally { scope.cancel() }
        }
    }

    @Test(timeout = 10_000) fun `checking a saved application never resends it and an offline home retains its own roster until denied`() = runBlocking {
        withContext(WindowDispatcher) {
            val scope = CoroutineScope(WindowDispatcher + SupervisorJob())
            var calls = 0
            var confirmations = 0
            val home = DesktopHome(remote.serverId, "office", { req ->
                assertEquals("list", req.action)
                when (++calls) {
                    1 -> HostReply(false, "AUTH")
                    2 -> remote
                    3 -> throw IOException()
                    4 -> remote.copy(assistants = emptyList()).also { assertEquals(remote.changeToken, req.changeToken) }
                    else -> HostReply(false, "AUTH")
                }
            }, grant.id, confirmed = false, onConfirmed = { confirmations++ })
            suspend fun checkState(expected: HomeState, count: Int) {
                val refreshed = CompletableDeferred<Unit>()
                home.watch(scope) { refreshed.complete(Unit) }
                refreshed.await()
                assertEquals(expected, home.state)
                assertEquals(count, home.friends.size)
            }
            try {
                checkState(HomeState.WAITING, 0)
                assertFalse(home.confirmed)
                checkState(HomeState.ONLINE, 1)
                assertTrue(home.confirmed)
                checkState(HomeState.OFFLINE, 1)
                checkState(HomeState.ONLINE, 1)
                checkState(HomeState.DENIED, 0)
                assertNull(home.services)
                assertEquals(1, confirmations)
            } finally { home.close(); scope.cancel() }
        }
    }

    @Test(timeout = 10_000) fun `a saved VPS application needs an explicit check and a failed login hides the old roster without claiming revocation`() = runBlocking {
        withContext(WindowDispatcher) {
            val scope = CoroutineScope(WindowDispatcher + SupervisorJob())
            var calls = 0
            val home = DesktopHome(remote.serverId, "office", { req ->
                assertEquals("list", req.action)
                when (++calls) {
                    1 -> remote
                    2 -> throw com.henry.dalapp.env.ClientLoginUnconfirmed()
                    else -> throw com.henry.dalapp.env.SshHostChanged()
                }
            }, grant.id, confirmed = false, awaitManager = true)
            try {
                assertEquals(HomeState.WAITING, home.state)
                assertEquals(0, calls)
                for (expected in listOf(HomeState.ONLINE, HomeState.CHECK_ACCESS, HomeState.IDENTITY_CHANGED)) {
                    val refreshed = CompletableDeferred<Unit>()
                    home.watch(scope) { refreshed.complete(Unit) }
                    refreshed.await()
                    assertEquals(expected, home.state)
                    assertEquals(if (expected == HomeState.ONLINE) 1 else 0, home.friends.size)
                }
            } finally { home.close(); scope.cancel() }
        }
    }

    @Test(timeout = 10_000) fun `read only cannot send approve stop or attach even through keyboard commands`() = runBlocking {
        withContext(WindowDispatcher) {
            val events = mutableListOf<HostRequest>()
            val ready = CompletableDeferred<Unit>()
            val approval = HostRun("shared", "APPROVAL", approvalId = "same")
            val home = DesktopHome(remote.serverId, "office", { req ->
                events.add(req); page(req, remote, approval)
            }, grant.id)
            lateinit var chat: Conversation
            chat = Conversation(ChatAddress(home, owner.id), this, ClientRights()) { if (chat.verified) ready.complete(Unit) }
            try {
                chat.watch(); ready.await()
                chat.draft = "do not send"
                chat.decide(approval, com.henry.dalapp.agent.ApprovalDecision(true)); chat.stop(approval)
                assertFalse(chat.canAttach)
                assertFalse(chat.canStop)
                chat.send(remoteServices); yield()
                assertTrue(events.all { it.action == "chat" })
            } finally { chat.discard(); home.close() }
        }
    }
}
