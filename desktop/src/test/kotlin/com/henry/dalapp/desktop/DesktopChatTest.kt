package com.henry.dalapp.desktop

import com.henry.dalapp.agent.*
import com.henry.dalapp.host.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.awt.Container
import java.awt.event.ActionEvent
import java.io.IOException
import javax.swing.*

class DesktopChatTest {
    private val model = DesktopModel("model", "Fixture", "Test", HostModelGrant("service", 13))
    private val services = DesktopServices(listOf(model), HostCompaction(), 5, emptyList(), 0, 0)
    private val owner = HostAssistant("owner", "小林", model.id, revision = 3)
    private fun chat(request: HostRequest, active: HostRun? = null) = HostReply(true,
        assistants = listOf(owner.copy(active = active)), changeToken = "head", history = HostHistoryReply("epoch"),
        messages = if (request.after == null) listOf(AgentMessage(role = MessageRole.ASSISTANT, content = "text")) else emptyList(),
        firstSequence = if (request.after == null) 1 else 0, lastSequence = if (request.after == null) 1 else 0)

    @Test(timeout = 12_000) fun `lost send receipt checks exact run before clearing a draft and does not replay`() = runBlocking {
        withContext(WindowDispatcher) {
            val events = mutableListOf<HostRequest>()
            var run: HostRun? = null
            val acknowledged = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Unit>()
            val call: DesktopRpc = { req ->
                events.add(req)
                when (req.action) {
                    "chat" -> chat(req, run)
                    "send" -> { run = HostRun(req.runId, "RUNNING"); throw IOException() }
                    "run" -> HostReply(true, run = run)
                    else -> error("Unexpected action")
                }
            }
            lateinit var state: Conversation
            state = Conversation(ChatAddress(DesktopHome("home", LOCAL_DEVICE, call), owner.id), this,
                ClientRights(send = true, approve = true, stop = true, files = true)) {
                if (state.verified && state.editable) {
                    if (run != null) acknowledged.complete(Unit) else ready.complete(Unit)
                }
            }
            state.watch()
            try {
                ready.await()
                state.draft = "one"
                state.send(services); state.send(services)
                acknowledged.await()
                val send = events.single { it.action == "send" }
                assertEquals(send.runId, events.single { it.action == "run" }.runId)
                assertEquals(owner.revision, send.revision)
                assertEquals(model.grant, send.modelGrant)
                assertEquals(services.userGrant, send.userGrant)
                assertEquals("epoch", send.history?.epoch)
                assertEquals("one", send.text)
                assertEquals("", state.draft)
                assertEquals(run, state.active)
            } finally { state.pause() }
        }
    }

    @Test(timeout = 12_000) fun `a late approval click never decides a replacement and offline drafts survive`() = runBlocking {
        withContext(WindowDispatcher) {
            val old = HostRun("r", "APPROVAL", approvalId = "a")
            val next = old.copy(approvalId = "b")
            val ready = CompletableDeferred<Unit>()
            val nextPage = CompletableDeferred<Unit>()
            val sent = mutableListOf<HostRequest>()
            val call: DesktopRpc = { req ->
                sent.add(req)
                if (req.after == null) chat(req, old) else chat(req, next)
            }
            lateinit var state: Conversation
            state = Conversation(ChatAddress(DesktopHome("home", LOCAL_DEVICE, call), owner.id), this,
                ClientRights(send = true, approve = true, stop = true, files = true)) {
                if (state.active == old) ready.complete(Unit)
                if (state.active == next) nextPage.complete(Unit)
            }
            state.watch()
            try {
                ready.await(); state.draft = "unsent"; nextPage.await()
                state.decide(old, com.henry.dalapp.agent.ApprovalDecision(true))
                yield()
                assertTrue(sent.all { it.action == "chat" })
                assertEquals("unsent", state.draft)
            } finally { state.pause() }
        }
    }

    @Test fun `only a confirmed delivery shows its body and attachments stay with the question`() {
        val call = ToolCall("d", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"final answer"}""")
        val file = MessageAttachment(name = "record.txt", mimeType = "text/plain", localPath = "", sizeBytes = 8)
        val question = AgentMessage(role = MessageRole.USER, content = "summary", attachments = listOf(file))
        val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(call))
        val receipt = AgentMessage(role = MessageRole.TOOL, toolName = call.name, toolCallId = call.id,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, content = DeliverResponseProtocol.DELIVERY_RECEIPT)
        SwingUtilities.invokeAndWait {
            val address = ChatAddress(DesktopHome("home", LOCAL_DEVICE, { error("Unexpected download") }), owner.id)
            val transcript = Transcript({ error("Unexpected open") }) { error("Unexpected steps") }
            val page = HostedChatPages(history = listOf(question, reply).map(HostedMessage::from), first = 1)
            val text = transcript.pane.viewport.view as JTextPane
            transcript.render(address, page, true, Ink(false))
            assertFalse(text.text.contains("final answer"))
            assertTrue(text.text.lineSequence().any { file.name in it && question.content in it })
            transcript.render(address, page.copy(history = page.history + HostedMessage.from(receipt)), true, Ink(false))
            assertTrue(text.text.contains("final answer"))
            assertFalse(text.text.contains(receipt.content))
        }
    }

    @Test(timeout = 12_000) fun `settings and narrow layouts keep editor state and never submit on plain Enter`() = runBlocking {
        withContext(WindowDispatcher) {
            val scope = CoroutineScope(WindowDispatcher + SupervisorJob())
            val ready = CompletableDeferred<Unit>()
            val messages = Messages(scope, { req -> when (req.action) {
                "list" -> HostReply(true, changeToken = "roster", desktopServices = services, assistants = listOf(owner))
                "chat" -> chat(req).also { ready.complete(Unit) }
                else -> error("Unexpected write")
            } }, false, {}, null)
            fun layout(c: Container) { c.doLayout(); c.components.filterIsInstance<Container>().forEach { layout(it) } }
            fun editors(c: Container): List<JTextArea> = c.components.filterIsInstance<JTextArea>().filter { it.isEditable } +
                c.components.filterIsInstance<Container>().flatMap { editors(it) }
            fun shortcut(key: String) { messages.actionMap.get(key).actionPerformed(ActionEvent(messages, 0, "")) }
            try {
                messages.setSize(1040, 730); layout(messages)
                messages.start(); ready.await(); yield(); layout(messages)
                val input = editors(messages).single()
                input.text = "未发送的草稿"
                input.select(1, 4)
                assertNotEquals(input.inputMap.get(KeyStroke.getKeyStroke("ENTER")), input.inputMap.get(KeyStroke.getKeyStroke("ctrl ENTER")))
                shortcut("ctrl COMMA"); layout(messages)
                messages.setSize(370, 540); layout(messages); shortcut("ESCAPE"); layout(messages)
                assertSame(input, editors(messages).single())
                assertEquals("未发送的草稿", input.text)
                assertEquals(1, input.selectionStart); assertEquals(4, input.selectionEnd)
                val desk = messages.components.filterIsInstance<ReadingDesk>().single()
                for (width in listOf(355, 674, 675, 924, 925, 1200, 2557)) {
                    desk.setSize(width, 640)
                    for (mode in ReadingMode.entries) {
                        desk.showMode(mode); layout(desk)
                        val shown = desk.components.filter { it.isVisible }
                        assertTrue(shown.all { it.width > 0 && it.x >= 0 && it.x + it.width <= width })
                        assertEquals(width, shown.sumOf { it.width })
                        if (desk.narrow) assertEquals(1, shown.size)
                    }
                }
            } finally { scope.cancel() }
        }
    }
}
