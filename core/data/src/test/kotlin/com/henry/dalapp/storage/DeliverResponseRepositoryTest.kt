package com.henry.dalapp.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.henry.dalapp.agent.AgentJson
import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.DeliverResponseConfig
import com.henry.dalapp.agent.DeliverResponseProtocol
import com.henry.dalapp.agent.GroupEvent
import com.henry.dalapp.agent.GroupMember
import com.henry.dalapp.agent.GroupProfile
import com.henry.dalapp.agent.GroupThread
import com.henry.dalapp.agent.MessageAttachment
import com.henry.dalapp.agent.PreviewKind
import com.henry.dalapp.agent.chatPreview
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.agent.ToolReceipts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DeliverResponseRepositoryTest {
    private lateinit var context: Context
    private lateinit var db: LocalDatabases
    private lateinit var repo: DalappRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = memoryDatabases(context)
        val root = context.cacheDir.resolve("deliver-response-test")
        repo = DalappRepository(
            db,
            AssistantDirectories(root.resolve("assistants"), db.main.memoryDao()),
            root.resolve("skills"),
            AppPreferencesStore(context),
            AttachmentStore(root.resolve("attachments")),
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `preview chooses live committed deliveries and updates after removal without counting prompts`() = runTest {
        val question = AgentMessage(role = MessageRole.USER, content = "Question", createdAt = 300L)
        val id = repo.saveQuestion(repo.ensureAssistant(), question, "model")
        val delivery = AgentMessage(role = MessageRole.ASSISTANT, createdAt = 400L, content = "Work in progress",
            toolCalls = listOf(ToolCall("reply", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"**Original**"}""")))
        repo.commitReply(id, delivery)
        assertEquals(question.id, repo.observeChatPreviews().first().getValue(id).id)
        assertTrue(repo.searchMessages(delivery.content, id).isEmpty())
        assertTrue(repo.searchMessages("Original", id).isEmpty())
        repo.appendMessage(id, AgentMessage(role = MessageRole.TOOL, toolCallId = "reply",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, toolStatus = ToolOutcomeStatus.SUCCEEDED, createdAt = 500L))
        repo.appendMessage(id, AgentMessage(role = MessageRole.NOTICE, content = "Process detail", createdAt = 600L))
        val head = repo.observeChatPreviews().first().getValue(id)
        assertEquals(delivery.id, head.id)
        assertEquals(delivery.id, head.lastIncomingId)
        assertEquals(1, head.incoming)
        assertEquals(500L, head.createdAt)
        assertEquals("**Original**", head.text)
        repo.completeRun(id)
        val laterPosition = AgentMessage(role = MessageRole.USER, content = "Next question", createdAt = 100L)
        repo.saveQuestion(id, laterPosition, "model")
        repo.completeRun(id)
        val tail = repo.observeChatPreviews().first().getValue(id)
        assertEquals(laterPosition.id, tail.id)
        assertEquals(delivery.id, tail.lastIncomingId)
        repo.deleteMessage(id, delivery.id)
        val afterDelete = repo.observeChatPreviews().first().getValue(id)
        assertEquals(laterPosition.id, afterDelete.id)
        assertEquals(0, afterDelete.incoming)
        assertNull(afterDelete.lastIncomingId)
    }

    @Test
    fun `private preview uses committed product position and ignores failed and private tools`() = runTest {
        val question = AgentMessage(role = MessageRole.USER, content = "Make a picture", createdAt = 300L)
        val owner = repo.saveQuestion(repo.ensureAssistant(), question, "model")
        val imageTool = com.henry.dalapp.agent.IMAGE_GENERATE_TOOL_NAME
        val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(
            ToolCall("image", imageTool, "{}", providerId = "provider-image"),
            ToolCall("fail", imageTool, "{}"), ToolCall("read", "read_image", "{}"),
        ))
        repo.commitReply(owner, batch)
        val file = MessageAttachment(kind = com.henry.dalapp.agent.AttachmentKind.IMAGE,
            name = "internal.png", mimeType = "image/png", localPath = "/private/image.png")
        val receipt = AgentMessage(role = MessageRole.TOOL, toolCallId = "provider-image", toolName = imageTool,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(file), createdAt = 100L)
        repo.appendMessage(owner, receipt)
        repo.appendMessage(owner, receipt.copy(id = "failed-image", toolCallId = "fail", toolStatus = ToolOutcomeStatus.FAILED))
        repo.appendMessage(owner, receipt.copy(id = "read-image", toolCallId = "read", toolName = "read_image"))
        val head = repo.observeChatPreviews().first().getValue(owner)
        assertEquals(receipt.id, head.id)
        assertEquals(receipt.id, head.lastIncomingId)
        assertEquals(100L, head.createdAt)
        assertEquals(1, head.incoming)
        assertEquals(PreviewKind.IMAGE, head.kind)
        assertEquals("", head.text)
    }

    @Test
    fun `group preview uses the original sender snapshot and ignores progress and roster changes`() {
        val sender = GroupMember("member", "Original name", "phone")
        val recentName = sender.copy(name = "Changed name")
        val photo = MessageAttachment(name = "file.png", mimeType = "image/png", localPath = "/secret/path")
        val output = GroupEvent(sender = sender, attachments = listOf(photo), createdAt = 2L)
        val group = GroupThread("group", listOf(
            GroupEvent(profile = GroupProfile("Group", listOf(sender))),
            GroupEvent(text = "Sent by the user"),
            output,
            GroupEvent(sender = recentName, text = "Working", progress = true, createdAt = 3L),
            GroupEvent(profile = GroupProfile("Group", listOf(recentName)), createdAt = 4L),
        ))
        val preview = checkNotNull(group.chatPreview())
        assertEquals(output.id, preview.id)
        assertEquals(2L, preview.createdAt)
        assertEquals(1, preview.incoming)
        assertEquals(sender.name, preview.sender)
        assertEquals(output.id, preview.lastIncomingId)
        assertEquals(PreviewKind.IMAGE, preview.kind)
        assertEquals(photo.name, preview.text)
        val mention = GroupEvent(mentions = listOf(sender.id), createdAt = 5L)
        val withMention = group.copy(events = group.events.dropLast(1) + mention + group.events.last())
        val sent = checkNotNull(withMention.chatPreview())
        assertEquals(mention.id, sent.id)
        assertEquals(mention.createdAt, sent.createdAt)
        assertEquals("@${sender.name}", sent.text)
        assertEquals(output.id, sent.lastIncomingId)
        assertEquals(1, sent.incoming)
    }

    @Test
    fun preferencesPersistDeliverResponseToggleAndNullDefaultOverride() = runTest {
        repo.preferences.update { it.copy(deliverResponse = DeliverResponseConfig(enabled = true, workRequirements = "Custom rule")) }
        val custom = repo.preferences.current().deliverResponse
        assertTrue(custom.enabled)
        assertTrue(custom.isOverridden)
        assertEquals("Custom rule", custom.effectiveWorkRequirements)

        repo.preferences.update { it.copy(deliverResponse = it.deliverResponse.copy(workRequirements = null)) }
        val restored = repo.preferences.current().deliverResponse
        assertTrue(restored.enabled)
        assertFalse(restored.isOverridden)
        assertEquals(DeliverResponseProtocol.DEFAULT_WORK_REQUIREMENTS, restored.effectiveWorkRequirements)
    }

    @Test
    fun regenerationConcludedByDeliverResponsePromotesDraftAndArchivesPriorReply() = runTest {
        val question = AgentMessage(role = MessageRole.USER, content = "Write a brief")
        val id = repo.saveQuestion(repo.ensureAssistant(), question, "model")
        val oldReply = AgentMessage(role = MessageRole.ASSISTANT, content = "Old plain reply")
        repo.commitReply(id, oldReply)

        val prefix = checkNotNull(repo.beginRegeneration(id, question.id, oldReply.id))
        assertEquals(listOf(question), prefix)

        val prelude = DeliverResponseProtocol.buildPreludeMessages(random = Random(2), callPrefix = "reg12345", now = 2000L)
        repo.appendPrelude(id, prelude)
        val deliverCall = ToolCall(
            id = "del_new",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"New delivered markdown reply"}""",
        )
        val newAssistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(deliverCall))
        val newReceipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "del_new",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )
        repo.commitReply(id, newAssistant)
        repo.appendMessage(id, newReceipt)
        assertEquals(prelude + listOf(newAssistant, newReceipt), repo.observeRegenerationDraft(id).first()?.messages)

        repo.completeRun(id)

        assertNull(repo.observeRegenerationDraft(id).first())
        val saved = repo.getMessages(id)
        assertEquals(listOf(question) + prelude + listOf(newAssistant, newReceipt), saved)
        val receipts = ToolReceipts(saved)
        assertEquals("New delivered markdown reply", DeliverResponseProtocol.deliveredBodyOrNull(newAssistant, receipts))
        val archived = repo.observeReplyVersions(id).first()[question.id].orEmpty()
        assertEquals(1, archived.size)
        assertFalse(archived[0].interrupted)
        assertEquals(listOf(oldReply), archived[0].messages)
    }

    @Test
    fun searchFindsDeliveredBodyIgnoresPreludeAndDeleteCleansPairedPrelude() = runTest {
        val question = AgentMessage(role = MessageRole.USER, content = "Question")
        val id = repo.saveQuestion(repo.ensureAssistant(), question, "model")
        val prelude = DeliverResponseProtocol.buildPreludeMessages(random = Random(4), callPrefix = "srch1234", now = 3000L)
        repo.appendPrelude(id, prelude)
        val deliverCall = ToolCall(
            id = "del_srch",
            name = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            argumentsJson = """{"body":"UniqueKeywordAlpha in delivered reply"}""",
        )
        val assistant = AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(deliverCall))
        val receipt = AgentMessage(
            role = MessageRole.TOOL,
            toolCallId = "del_srch",
            toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            toolStatus = ToolOutcomeStatus.SUCCEEDED,
            content = DeliverResponseProtocol.DELIVERY_RECEIPT,
        )
        repo.commitReply(id, assistant)
        repo.appendMessage(id, receipt)
        repo.completeRun(id)

        val hits = repo.searchMessages("UniqueKeywordAlpha")
        assertEquals(1, hits.size)
        assertEquals(assistant.id, hits[0].messageId)
        assertEquals("UniqueKeywordAlpha in delivered reply", hits[0].content)
        assertTrue(repo.searchMessages(DeliverResponseProtocol.DELIVER_RESPONSE_TOOL).isEmpty())
        assertTrue(repo.searchMessages(prelude[0].content).isEmpty())
        assertTrue(repo.searchMessages(prelude[2].content).isEmpty())

        repo.deleteMessage(id, assistant.id)
        assertEquals(listOf(question), repo.getMessages(id))
    }

    @Test
    fun searchMatchesDecodedDeliveryAndScopeReceiptsToTheirOwnBatch() = runTest {
        val body = """Path "C:\work\report" and 100%_done""" + "\nSecond line"
        val older = deliverySearchMessage("older", "unconfirmed $body", createdAt = 1)
        val failed = deliverySearchMessage("failed", "failed $body", createdAt = 2)
        val current = deliverySearchMessage("current", body, createdAt = 3).copy(content = "intermediate narration")
        val plain = AgentMessage(role = MessageRole.ASSISTANT, content = "普通答复 $body", createdAt = 4)
        val user = AgentMessage(role = MessageRole.USER, content = "用户原文 $body", createdAt = 5)
        val misleading = AgentMessage(role = MessageRole.USER, content = "100XXdone", createdAt = 6)
        val owner = insertSearchHistory("Search escapes", listOf(
            older, failed, deliverySearchReceipt(ToolOutcomeStatus.FAILED), deliverySearchReceipt(),
            current, AgentMessage(role = MessageRole.NOTICE, content = "not a batch boundary"), deliverySearchReceipt(),
            plain, user, misleading,
        ))

        for (fragment in listOf("\"C:\\work\\report\"", "%_done\nSecond", "100%_done")) {
            val hits = repo.searchMessages(fragment)
            assertEquals(listOf(user.id, plain.id, current.id), hits.map { it.messageId })
            assertEquals(listOf(user.content, plain.content, body), hits.map { it.content })
        }
        assertTrue(repo.searchMessages("intermediate narration").isEmpty())
        assertTrue(repo.searchMessages("failure receipt detail").isEmpty())

        // A previously missing receipt must become visible on the next search, not be cached across reads.
        val newDelivery = deliverySearchMessage("new", "fresh delivery", createdAt = 7)
        repo.appendMessage(owner, newDelivery)
        assertTrue(repo.searchMessages("fresh delivery").isEmpty())
        repo.appendMessage(owner, deliverySearchReceipt())
        assertEquals(listOf(newDelivery.id), repo.searchMessages("fresh delivery").map { it.messageId })
    }

    @Test
    fun searchContinuesPastFalseCandidatesAndReturnsFortyRealHitsInStableOrder() = runTest {
        val needle = "ranked keyword"
        val matching = (0 until 43).map { index ->
            deliverySearchMessage("match-${index.toString().padStart(2, '0')}", "$needle $index", createdAt = 1)
        }
        val decoys = (0 until 95).map {
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(ToolCall(
                "metadata-$it", "ordinary_tool",
                AgentJson.encodeToString(mapOf("arg" to "$needle ${DeliverResponseProtocol.DELIVER_RESPONSE_TOOL}")),
            )), createdAt = 2)
        }
        val older = insertSearchHistory("search-old", matching.take(25).flatMap { listOf(it, deliverySearchReceipt()) })
        insertSearchHistory("search-new", matching.drop(25).flatMap { listOf(it, deliverySearchReceipt()) } + decoys)

        val scoped = repo.searchMessages(needle, older)
        assertEquals(matching.take(25).asReversed().map { it.id }, scoped.map { it.messageId })
        val hits = repo.searchMessages(needle)
        assertEquals(matching.asReversed().take(40).map { it.id }, hits.map { it.messageId })
    }

    private suspend fun insertSearchHistory(name: String, messages: List<AgentMessage>): String {
        val owner = repo.createAssistant(name)
        messages.forEachIndexed { index, message -> db.main.conversationDao().upsertMessage(message.toEntity(owner, index * 2)) }
        return owner
    }

    private fun deliverySearchMessage(id: String, body: String, createdAt: Long) = AgentMessage(
        id = id, role = MessageRole.ASSISTANT, createdAt = createdAt,
        toolCalls = listOf(ToolCall("local-$id", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL,
            AgentJson.encodeToString(mapOf("body" to body)), providerId = "reused-provider-id")),
    )

    private fun deliverySearchReceipt(status: ToolOutcomeStatus = ToolOutcomeStatus.SUCCEEDED) = AgentMessage(
        role = MessageRole.TOOL, toolCallId = "reused-provider-id",
        toolName = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, toolStatus = status,
        content = if (status == ToolOutcomeStatus.FAILED) "failure receipt detail" else DeliverResponseProtocol.DELIVERY_RECEIPT,
    )
}
