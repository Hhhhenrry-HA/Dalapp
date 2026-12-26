package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal fun GroupInput.forServer() = copy(thread = thread.copy(events = thread.events.map { it.groupReplicaProjection() }))

class GroupTurnTest {
    private val phone = GroupMember("a", "Sam", "phone")
    private val server = GroupMember("b", "Sam", "server")
    private val profile = GroupProfile("Review", listOf(phone, server))
    private val created = GroupEvent(profile = profile)
    private val trigger = GroupEvent(text = "Review", mentions = listOf(phone.id))
    private val thread = GroupThread("room", listOf(created, trigger))
    private val input = GroupInput(thread, phone.id, trigger.id)

    @Test fun progressIsPublicTextOnlyAndNeverCompletesOrReopensATurn() {
        val row = AgentMessage(role = MessageRole.ASSISTANT, content = "Status", toolCalls = listOf(ToolCall("1", "inspect", "{}")))
        assertNull(row.copy(isStreaming = true).groupProgress())
        assertNull(row.copy(content = " ").groupProgress())
        assertNull(row.copy(toolCalls = listOf(ToolCall("2", GROUP_REPLY, "{}"))).groupProgress())
        val ledger = GroupHistory()
        assertTrue(thread.events.all(ledger::append))
        val first = checkNotNull(row.groupProgress()).event(phone, trigger.id)
        assertFalse(ledger.append(first.copy(mentions = listOf(server.id))))
        assertFalse(ledger.append(first.copy(sender = null)))
        assertTrue(ledger.append(first))
        assertFalse(ledger.append(first))
        fun next() = first.copy(id = java.util.UUID.randomUUID().toString())
        assertTrue(ledger.append(next()))
        assertTrue(ledger.append(next().copy(progress = false)))
        assertFalse(ledger.append(next()))
        assertFalse(ledger.append(next().copy(progress = false)))
    }

    @Test fun oversizedProgressAcknowledgesTheStepWithoutTransportingItsBody() {
        val step = AgentMessage(role = MessageRole.ASSISTANT, content = "x".repeat(100_000),
            toolCalls = listOf(ToolCall("one", "lookup", "{}")))
        val small = checkNotNull(step.groupProgress())
        assertEquals(step.content, small.text)
        assertNotEquals(step.id, small.id)
        for (body in listOf("界".repeat(180_000), "\u0001".repeat(100_000))) {
            val skipped = checkNotNull(step.copy(content = body).groupProgress())
            assertEquals(small.id, skipped.id)
            assertNull(skipped.text)
            assertTrue(runCatching { skipped.event(phone, trigger.id) }.isFailure)
        }
    }

    @Test fun idleMemberSeesStoredWorkWithoutAnotherQuestionOrNewFileGrant() {
        val first = GroupTurn(input)
        val work = listOf(GroupWork(trigger.id, listOf(first.question, AgentMessage(role = MessageRole.ASSISTANT, content = "answer"))))
        val idle = GroupTurn.idle(thread, phone.id, remote = false)
        assertEquals(first.history(work).dropLast(1), idle.history(work))
        assertEquals(first.tool().definition, idle.tool().definition)
        assertEquals(thread.events.size, GroupTurn.idle(thread, server.id, remote = true).history(emptyList()).size)
        assertTrue(runCatching { GroupTurn.idle(thread, "outsider", remote = false) }.isFailure)
    }

    @Test fun onlySelectedIdentityCanRespondAndPlainReplyEndsRelay() {
        val plain = trigger.copy(text = "@Sam", mentions = emptyList())
        assertTrue(runCatching { GroupTurn(input.copy(thread = thread.copy(events = listOf(created, plain)))) }.isFailure)
        assertTrue(runCatching { GroupTurn(input.copy(memberId = server.id)) }.isFailure)
        val answer = AgentMessage(role = MessageRole.ASSISTANT, content = "@Sam")
        assertEquals(GroupOutput(answer.content, emptyList(), trigger.id), GroupTurn(input).result(listOf(answer)))
        for (draft in listOf(answer.copy(isStreaming = true), answer.copy(isError = true), answer.copy(privateToTurn = true))) {
            assertTrue(runCatching { GroupTurn(input).result(listOf(draft)) }.isFailure)
        }
    }

    @Test fun structuredMentionRejectsNamesSelfAndUnknownIds() = runTest {
        val turn = GroupTurn(input)
        val tool = turn.tool()
        fun args(id: String) = buildJsonObject {
            put("text", "Review")
            put("mentions", JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(id))))
        }
        for (id in listOf(phone.name, phone.id, "missing")) {
            assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args(id)).status)
        }
        assertTrue(tool.concludesTurn)
        val pending = tool.prepare(args(server.id))
        val expected = GroupOutput("Review", listOf(server.id), trigger.id)
        assertEquals(expected, AgentJson.decodeFromJsonElement<GroupOutput>(checkNotNull(pending.preview)))
        val fallback = AgentMessage(role = MessageRole.ASSISTANT, content = "No relay")
        assertTrue(turn.result(listOf(fallback)).mentions.isEmpty())
        assertEquals(ToolOutcomeStatus.SUCCEEDED, pending().status)
        assertEquals(expected, turn.result(emptyList()))
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(args(server.id)).status)
    }

    @Test fun deliveryValidatesTheWholeMessageBeforeApprovalAndUsesTheQuotedEvent() = runTest {
        val earlier = GroupEvent(text = "Offer")
        val extended = thread.copy(events = listOf(created, earlier, trigger))
        val turn = GroupTurn(input.copy(thread = extended), delivery = DeliverResponseConfig(enabled = true))
        val tool = turn.tool()
        val body = "    quoted code\n"
        val written = buildJsonObject { put("body", body); put("replyTo", earlier.id) }
        fun ask(id: String) = buildJsonObject {
            written.forEach { (key, value) -> put(key, value) }
            putJsonArray("mentions") { add(id); add(id) }
        }
        val invalid = listOf(ask(phone.id), ask("missing"), ask(server.name),
            buildJsonObject { put("body", " ") }, buildJsonObject { put("text", "Wrong route") },
            buildJsonObject { put("body", body); put("replyTo", created.id) },
            buildJsonObject { put("body", body); putJsonArray("mentions") {} })
        for (args in invalid) {
            val proposal = tool.prepare(args)
            assertNull(proposal.preview)
            assertEquals(ToolOutcomeStatus.FAILED, proposal.failure?.status)
        }
        assertFalse(tool.requiresApproval(ApprovalMode.ASK, written))
        assertNull(tool.prepare(written).preview)
        val args = ask(server.id)
        assertTrue(tool.requiresApproval(ApprovalMode.ASK, args))
        assertFalse(tool.requiresApproval(ApprovalMode.AUTO, args))
        val pending = tool.prepare(args)
        val expected = GroupOutput(body, listOf(server.id), earlier.id)
        assertEquals(expected, AgentJson.decodeFromJsonElement<GroupOutput>(checkNotNull(pending.preview)))
        assertEquals(ToolOutcomeStatus.SUCCEEDED, pending().status)
        assertEquals(expected, turn.result(emptyList()))
        assertEquals(ToolOutcomeStatus.FAILED, tool.execute(written).status)
    }

    @Test fun editingRosterPreservesPrefixAndPeersDoNotSeePrivateWork() {
        val first = GroupTurn(input)
        val original = first.history(emptyList())
        val receipt = AgentMessage(role = MessageRole.ASSISTANT, content = "private")
        val work = GroupWork(trigger.id, listOf(first.question, receipt))
        val reply = GroupEvent(sender = phone, text = "public", triggerId = trigger.id, mentions = listOf(server.id))
        val updated = GroupEvent(profile = profile.copy(title = "Next", announcement = "new", members = listOf(phone, server.copy(name = "Lee"))))
        val next = GroupEvent(text = "Next", mentions = listOf(phone.id))
        val extended = thread.copy(events = thread.events + listOf(reply, updated, next))
        val second = GroupTurn(GroupInput(extended, phone.id, next.id))
        assertEquals(first.prompt("base", true), second.prompt("base", true))
        assertEquals(first.tool().definition, second.tool().definition)
        assertEquals(original + receipt, second.history(listOf(work)).take(original.size + 1))
        val peer = GroupTurn(GroupInput(extended, server.id, reply.id)).history(emptyList())
        assertFalse(peer.any { it.id == receipt.id })
        val row = AgentJson.parseToJsonElement(peer[2].content).jsonObject
        assertEquals(JsonPrimitive(phone.id), row.getValue("assistant").jsonObject["id"])
        assertEquals(JsonPrimitive(reply.text), row["text"])
        assertFalse("owner" in row)
    }

    @Test fun handingBackAGroupTurnPublishesOnlyTheExplanationEvenWithEarlierProducts() {
        val image = MessageAttachment(name = "new.png", mimeType = "image/png", localPath = "/local/image", kind = AttachmentKind.IMAGE)
        val draw = AgentMessage(role = MessageRole.TOOL, toolName = IMAGE_GENERATE_TOOL_NAME,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(image))
        for (status in listOf("waiting", "blocked")) {
            val plan = ToolCall("p", TASK_PLAN_TOOL_NAME,
                """{"goal":"Draw","steps":[{"title":"Verify","status":"pending"}],"status":"$status","reason":"Ask user"}""")
            val rows = listOf(draw, AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(plan)),
                AgentMessage(role = MessageRole.TOOL, toolName = plan.name, toolCallId = plan.id, content = plan.argumentsJson,
                    toolStatus = ToolOutcomeStatus.SUCCEEDED), AgentMessage(role = MessageRole.ASSISTANT, content = "Which version?"))
            assertEquals(GroupOutput("Which version?", emptyList(), trigger.id), GroupTurn(input).result(rows))
            assertEquals(null, recoveredGroupOutput(rows))
        }
    }

    @Test fun recoveryScopesProductsToTheQuestionAndHonorsAnOrderedReplyBeforeTerminalNotices() {
        val image = MessageAttachment(name = "new.png", mimeType = "image/png", localPath = "/local/new", kind = AttachmentKind.IMAGE)
        val draw = AgentMessage(role = MessageRole.TOOL, toolName = IMAGE_GENERATE_TOOL_NAME,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(image))
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "/local/audio", transcript = "Hi")
        val reply = AgentMessage(role = MessageRole.ASSISTANT, content = "draft", attachments = listOf(voice),
            expression = ReplyLayout(listOf(ReplyPart(ReplyKind.TEXT, 5), ReplyPart(ReplyKind.VOICE))))
        val ended = AgentMessage(role = MessageRole.NOTICE, isError = true)
        val turn = GroupTurn(input)
        val other = trigger.copy(id = java.util.UUID.randomUUID().toString())
        val next = GroupTurn(GroupInput(thread.copy(events = thread.events + other), phone.id, other.id))
        val work = listOf(GroupWork(other.id, listOf(turn.question, draw, next.question, reply, ended)))
        assertEquals(GroupOutput("", emptyList(), trigger.id, listOf(image)), turn.recoverMedia(work))
        assertEquals(GroupOutput("", emptyList(), other.id, listOf(voice)), next.recoverMedia(work))
        assertEquals(GroupOutput("", emptyList(), attachments = listOf(voice)), recoveredGroupOutput(listOf(draw, reply, ended)))
        val failed = reply.copy(attachments = emptyList(), expression = ReplyLayout(listOf(ReplyPart(ReplyKind.VOICE_FAILED, 5))))
        assertNull(recoveredGroupOutput(listOf(draw, failed, ended)))
        for (invalid in listOf(draw.copy(privateToTurn = true), draw.copy(isError = true), draw.copy(isStreaming = true),
            draw.copy(toolStatus = ToolOutcomeStatus.UNCONFIRMED), draw.copy(toolName = READ_IMAGE_TOOL_NAME),
            draw.copy(attachments = listOf(image.copy(awaitingReview = true))), reply.copy(isStreaming = true),
            reply.copy(expression = null))) {
            assertNull(recoveredGroupOutput(listOf(draw, next.question, invalid, ended)))
        }
    }

    @Test fun onlySuccessfulGeneratedMediaArePublicAndPrivateCopiesAreNotReplayedTwice() = runTest {
        val image = MessageAttachment(name = "new.png", mimeType = "image/png", localPath = "/local/image", kind = AttachmentKind.IMAGE)
        val voice = MessageAttachment(name = "voice.mp3", mimeType = "audio/mpeg", localPath = "/local/audio", transcript = "Hi")
        val draw = AgentMessage(role = MessageRole.TOOL, toolName = IMAGE_GENERATE_TOOL_NAME,
            toolStatus = ToolOutcomeStatus.SUCCEEDED, attachments = listOf(image))
        val speak = draw.copy(toolName = GENERATE_SPEECH_TOOL, attachments = listOf(voice))
        val hidden = image.copy(id = "private")
        val work = listOf(draw.copy(toolName = READ_IMAGE_TOOL_NAME, attachments = listOf(hidden)),
            draw.copy(toolStatus = ToolOutcomeStatus.FAILED, attachments = listOf(hidden)), draw, speak)
        val turn = GroupTurn(input)
        val media = listOf(image, voice)
        val plain = turn.result(work + AgentMessage(role = MessageRole.ASSISTANT))
        assertEquals(media, plain.attachments)
        val event = GroupEvent(sender = phone, triggerId = trigger.id, attachments = plain.attachments)
        val next = GroupEvent(text = "Again", mentions = listOf(phone.id))
        val again = GroupInput(thread.copy(events = thread.events + event + next), phone.id, next.id)
        assertTrue(again.forServer().thread.events.all { it.attachments.isEmpty() })
        val ledger = GroupHistory()
        assertTrue(again.forServer().thread.events.all(ledger::append))
        val replay = GroupTurn(again).history(listOf(GroupWork(trigger.id, listOf(turn.question, draw, speak))))
        assertEquals(media, replay.flatMap { it.attachments })
        turn.tool().execute(buildJsonObject {
            put("text", "Review")
            put("mentions", JsonArray(listOf(JsonPrimitive(server.id))))
        })
        assertEquals(GroupOutput("Review", listOf(server.id), trigger.id, media), turn.result(work))
    }

    @Test fun authorizedFilesReachOnlyTheSelectedRecipientForTheCurrentUserEvent() {
        val old = MessageAttachment(name = "old.txt", mimeType = "text/plain", localPath = "/phone/old.txt")
        val current = old.copy(id = "current", name = "current.txt", localPath = "/phone/current.txt")
        val firstEvent = trigger.copy(mentions = listOf(phone.id, server.id), attachments = listOf(old),
            remoteAttachmentRecipients = listOf(server.id))
        val next = GroupEvent(text = "Next", mentions = listOf(phone.id, server.id),
            attachments = listOf(current), remoteAttachmentRecipients = listOf(server.id))
        val extended = thread.copy(events = listOf(created, firstEvent, next))
        val authorized = GroupInput(extended, server.id, next.id)
        assertEquals(listOf(current), authorized.authorizedAttachments())
        assertTrue(authorized.copy(memberId = phone.id).authorizedAttachments().isEmpty())
        val projected = authorized.forServer()
        assertTrue(projected.thread.events.all { it.attachments.isEmpty() })
        assertEquals(emptyList<String>(), projected.thread.events[1].remoteAttachmentRecipients)
        assertTrue(projected.thread.events.last().remoteAttachmentRecipients.isEmpty())

        val file = current.copy(localPath = "")
        val prior = GroupTurn(authorized.copy(triggerId = firstEvent.id).forServer(), listOf(old.copy(localPath = "")))
        val turn = GroupTurn(projected, listOf(file))
        val replay = turn.history(listOf(GroupWork(firstEvent.id, listOf(prior.question))))
        assertEquals(listOf(file), replay.flatMap { it.attachments })
        assertEquals(turn.question, replay.last())
    }

    @Test fun serverSnapshotCarriesNamesOnly() {
        val file = MessageAttachment(name = "review.txt", mimeType = "text/plain", localPath = "/phone/review.txt")
        val local = input.copy(thread = thread.copy(events = listOf(created, trigger.copy(attachments = listOf(file)))))
        val remote = local.forServer().thread.events.last()
        assertTrue(remote.attachments.isEmpty())
        assertEquals(listOf(file.name), remote.attachmentNames)
        assertEquals(file, local.thread.events.last().attachments.single())
    }
}
