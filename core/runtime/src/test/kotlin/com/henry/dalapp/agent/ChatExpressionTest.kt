package com.henry.dalapp.agent

import com.henry.dalapp.speech.TtsConfig
import com.henry.dalapp.speech.TtsProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChatExpressionTest {
    private val reference = byteArrayOf(-1, -40, -1, 13)
    private val profile = ResidentProfile("Sam", expression = FriendExpression(
        appearance = "black hair", portraits = listOf(PortraitRef.from(reference)),
        voice = VoiceBinding(TtsProvider.OPENAI, "cedar")))
    private val camera = ImageGenConfig(ImageGenProvider.GPT_RESPONSES, apiKey = "test")
    private val voice = TtsConfig(TtsProvider.OPENAI, apiKey = "test", voiceId = "other")
    private val photo = MessageAttachment(name = "p.png", mimeType = "image/png", localPath = "p", kind = AttachmentKind.IMAGE, sizeBytes = 10)
    private val recording = MessageAttachment(name = "s.mp3", mimeType = "audio/mpeg", localPath = "s", transcript = "hello", sizeBytes = 10)
    private val imagePart = """{"type":"image","text":"kitchen","subjects":["self"]}"""
    private val spokenPart = """{"type":"voice","text":"hello"}"""
    private val sequence = """{"parts":[{"type":"text","text":"A"},$imagePart,$spokenPart,{"type":"text","text":"B"}]}"""
    private val speaker = GroupMember("a", "Sam", "phone")
    private val peer = GroupMember("b", "Sam", "server")
    private val question = GroupEvent(text = "photo", mentions = listOf(speaker.id))
    private fun group(delivery: Boolean = false) = GroupTurn(GroupInput(GroupThread("room", listOf(GroupEvent(profile =
        GroupProfile("room", listOf(speaker, peer))), question)), speaker.id, question.id),
        delivery = DeliverResponseConfig(enabled = delivery, workRequirements = "Review the scene."))

    private inner class Run(val group: GroupTurn? = null, delivery: Boolean = false) : LlmAdapter, ApprovalRequester {
        val registry = ToolRegistry(group?.replyTools() ?: if (delivery) createDeliverResponseTools(DeliverResponseConfig()) else emptyList(),
            group = group)
        val route = when {
            delivery || group?.delivery?.enabled == true -> DeliverResponseProtocol.DELIVER_RESPONSE_TOOL
            group != null -> GROUP_REPLY
            else -> SEND_EXPRESSION
        }
        val approvals = mutableListOf<ExpressionApproval>()
        val events = mutableListOf<AgentRunEvent>()
        val effects = TurnEffects()
        val drafts = mutableListOf<AgentMessage>()
        var approved = true
        var requests = 0
        var correction: ((LlmChatRequest) -> Unit)? = null
        var writes = 0
        var reads = 0
        var calls = emptyList<ToolCall>()
        var valid = true
        var draw: suspend (ImageGenRequest) -> MessageAttachment = { photo }
        var speak: suspend (TtsConfig, ExpressionPart) -> MessageAttachment = { _, _ -> recording }
        fun configure(person: ResidentProfile = profile, image: ImageGenConfig = camera, speech: TtsConfig = voice) {
            registry.enableExpression(person, ExpressionServices(image, speech,
                draw = { writes++; draw(it) }, speak = { config, part -> writes++; speak(config, part) },
                current = { _, _ -> valid }, portrait = { reads++; reference },
                guest = { member ->
                    assertEquals(peer, member)
                    assertEquals(1, approvals.size)
                    reads++
                    PortraitSubject(member.name, "red hair", emptyList())
                }))
        }
        override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean = error("unprepared")
        override suspend fun requestPreparedApproval(call: ToolCall, tool: ToolDefinition, preview: JsonObject): Boolean {
            assertEquals(0, reads + writes)
            approvals += checkNotNull(ExpressionApproval.review(preview, group?.input?.thread?.profile?.members.orEmpty(), group?.input?.memberId))
            return approved
        }
        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            if (++requests != 1) {
                check(requests == 2)
                checkNotNull(correction).invoke(request)
            }
            onDraft(StreamDraft(provisionalToolCalls = calls))
            assertEquals(0, reads + writes)
            return LlmChatResult("", toolCalls = calls, providerPayloadJson = "{}",
                requestLog = RequestLogEntry(provider = request.preset.provider, model = "model", url = "mock"))
        }
        override suspend fun fetchModels(preset: ModelPreset) = emptyList<String>()
        suspend fun run(json: String = sequence, mode: ApprovalMode = ApprovalMode.ASK, sibling: ToolCall? = null): AgentMessage {
            calls = listOfNotNull(ToolCall("r", route, json), sibling)
            val result = AgentRunner(this).run(ModelPreset(name = "m", model = "model"), "", emptyList(), registry, mode, this, effects = effects,
                onStreamDraft = { drafts += it }, onEvent = { events += it })
            return result.single()
        }
    }

    @Test fun bothPrivateRoutesWaitForAllResultsAndDeliverOneAnswerInSceneOrder() = runTest {
        for (delivery in listOf(false, true)) {
            val run = Run(delivery = delivery)
            val done = CompletableDeferred<Unit>()
            run.draw = { request ->
                done.await()
                assertEquals(1, request.maxImages)
                assertEquals(1, request.portraitSubjects.single().references.size)
                photo
            }
            run.speak = { settings, part ->
                assertEquals("cedar", settings.voiceId)
                assertEquals(recording.transcript, part.text)
                done.complete(Unit)
                recording
            }
            run.configure()
            assertEquals(1, run.registry.definitions().count { it.name == run.route || it.name == SEND_EXPRESSION })
            val result = run.run()
            assertTrue(result.validExpression())
            assertEquals("A\n\nB", result.content)
            assertEquals(listOf(photo, recording), result.attachments)
            assertEquals(listOf(ReplyKind.TEXT, ReplyKind.IMAGE, ReplyKind.VOICE, ReplyKind.TEXT), result.expression!!.parts.map { it.kind })
            assertEquals(result, run.events.filterIsInstance<AgentRunEvent.AssistantCommitted>().single().message)
            assertNull(result.providerPayloadJson)
            assertEquals(2, run.writes)
            assertEquals(1, run.approvals.single().selfReferences)
            assertTrue(run.drafts.all { it.toolCalls.isEmpty() && it.attachments.isEmpty() })
            assertEquals(result.id, run.drafts.last().id)
        }
    }

    @Test fun invalidOrDeclinedBatchAndStaleSettingsNeverReachEitherProvider() = runTest {
        for (bad in listOf("""{"parts":[$imagePart,$imagePart]}""", """{"parts":[$imagePart,{"type":"voice","text":"x","voice":"other"}]}""",
            """{"parts":[{"type":"image","text":"x","subjects":["stranger"]}]}""")) {
            val run = Run().apply { configure() }
            assertTrue(runCatching { run.run(bad) }.exceptionOrNull() is InterruptedReply)
            assertEquals(0, run.reads + run.writes + run.approvals.size)
        }
        val mixed = Run().apply { configure() }
        assertTrue(runCatching { mixed.run(sibling = ToolCall("w", "write", "{}")) }.exceptionOrNull() is InterruptedReply)
        assertEquals(0, mixed.reads + mixed.writes + mixed.approvals.size)
        for (accept in listOf(true, false)) {
            val run = Run().apply { configure(); approved = accept; valid = !accept }
            assertTrue(runCatching { run.run() }.exceptionOrNull() is ExpressionProblem)
            assertEquals(1, run.approvals.size)
            assertEquals(0, run.reads + run.writes)
        }
    }

    @Test fun onlyStoppingAfterMediaSubmissionLosesTheOutcome() = runTest {
        for (submitted in listOf(false, true)) {
            val run = Run().apply {
                configure()
                draw = {
                    if (submitted) checkNotNull(currentCoroutineContext()[MediaDispatch]).submit()
                    throw CancellationException()
                }
            }
            val failure = runCatching { run.run("""{"parts":[$imagePart]}""") }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(submitted, run.effects.unconfirmed)
            assertTrue(run.events.none { it is AgentRunEvent.AssistantCommitted })
        }
    }

    @Test fun anUnknownPaidResultKeepsOnlyFinishedFilesWithoutPublishingOrRetrying() = runTest {
        for (room in listOf(null, group())) {
            val run = Run(room).apply { configure(); draw = { throw java.io.IOException() } }
            val failure = runCatching { run.run(sequence) }.exceptionOrNull()
            assertTrue((failure as? IncompleteToolWork)?.unconfirmed == true)
            assertEquals(1, run.requests)
            assertTrue(run.events.none { it is AgentRunEvent.AssistantCommitted })
            val partial = run.events.filterIsInstance<AgentRunEvent.AssistantInterrupted>().single().message
            assertEquals(listOf(recording), partial.attachments)
            assertTrue(partial.content.isEmpty())
        }
    }

    @Test fun failedSlotsRetainOnlySpokenWordsAndConfirmedProductsWithoutRetrying() = runTest {
        val run = Run().apply { configure(); speak = { _, _ -> throw com.henry.dalapp.speech.SpeechException(com.henry.dalapp.speech.SpeechError.HTTP, 403) } }
        val result = run.run()
        assertTrue(result.validExpression())
        assertEquals(listOf(photo), result.attachments)
        assertEquals("A\n\nhello\n\nB", result.content)
        assertEquals("A\n\nB", result.writtenText())
        assertEquals(2, run.writes)
        val other = Run().apply { configure(); draw = { throw ImageServiceFailure("not public", 402) } }
        val voiceOnly = other.run("""{"parts":[$imagePart,$spokenPart]}""")
        assertEquals(listOf(recording), voiceOnly.attachments)
        assertEquals(MediaFailure.BALANCE, voiceOnly.expression!!.parts.first().failure)
        assertTrue(voiceOnly.content.isEmpty())
    }

    @Test fun cancellationExposesOnlyFinishedMediaAndDoesNotPromoteTheVersion() = runTest {
        val run = Run().apply { configure() }
        val ready = CompletableDeferred<Unit>()
        run.draw = { awaitCancellation() }
        run.speak = { _, _ -> ready.complete(Unit); recording }
        val task = launch { run.run() }
        ready.await()
        task.cancelAndJoin()
        assertTrue(task.isCancelled)
        val partial = run.events.filterIsInstance<AgentRunEvent.AssistantInterrupted>().single().message
        assertEquals(listOf(recording), partial.attachments)
        assertTrue(partial.validExpression() && partial.content.isEmpty())
        assertFalse(run.events.any { it is AgentRunEvent.AssistantCommitted })
    }

    @Test fun appearancesAreOptInAndGuestConsentDoesNotDependOnToolMode() = runTest {
        val food = Run().apply { configure(); draw = { assertTrue(it.portraitSubjects.isEmpty()); photo } }
        assertEquals(listOf(photo), food.run("""{"parts":[{"type":"image","text":"food"}]}""", ApprovalMode.AUTO).attachments)
        assertEquals(0, food.approvals.size + food.reads)
        val room = group()
        val run = Run(room).apply { configure(); draw = {
            assertEquals(listOf("black hair", "red hair"), it.portraitSubjects.map { person -> person.appearance })
            assertEquals(2, it.portraitSubjects.distinctBy { person -> person.name }.size)
            photo
        } }
        val result = run.run("""{"mentions":["b"],"parts":[{"type":"image","text":"photo","subjects":["self","b"]}]}""", ApprovalMode.AUTO)
        assertEquals(listOf("self", "b"), run.approvals.single().subjects)
        val output = room.result(listOf(result))
        assertEquals(listOf(peer.id), output.mentions)
        assertEquals(result.expression, output.expression)
        assertEquals(listOf(photo), output.attachments)
        assertTrue(recoveredGroupOutput(listOf(result))!!.mentions.isEmpty())
    }

    @Test fun groupDeliveryUsesOneRouteAndReviewsTheCompleteMediaReplyOnce() = runTest {
        val room = group(delivery = true)
        val run = Run(room).apply { configure() }
        val names = run.registry.definitions().map { it.name }
        assertFalse(GROUP_REPLY in names || SEND_EXPRESSION in names)
        val definition = run.registry.definitions().single { it.name == DeliverResponseProtocol.DELIVER_RESPONSE_TOOL }
        assertEquals(setOf("body", "mentions", "replyTo", "parts"), definition.parametersSchema.getValue("properties").jsonObject.keys)
        val message = run.run("""{"mentions":["b"],"parts":[{"type":"text","text":"See this"},$imagePart,$spokenPart]}""")
        assertEquals(listOf(peer.id), run.approvals.single().mentions)
        val output = room.result(listOf(message))
        assertEquals(GroupOutput("See this", listOf(peer.id), question.id, listOf(photo, recording), message.expression), output)
        assertTrue(recoveredGroupOutput(listOf(message))!!.mentions.isEmpty())
    }

    @Test fun oversizedGroupMediaPreviewCanBeRewrittenBeforeAnyApprovalOrPaidRequest() = runTest {
        val room = group(delivery = true)
        val run = Run(room).apply { configure() }
        val expanded = JsonPrimitive("x" + "\u0001".repeat(12_000))
        run.correction = { request ->
            assertEquals(0, run.approvals.size + run.reads + run.writes)
            val receipt = request.messages.last()
            assertEquals(ToolOutcomeStatus.FAILED, receipt.toolStatus)
            assertEquals(JsonPrimitive("approval_too_large"), AgentJson.parseToJsonElement(receipt.content).jsonObject["error"])
            run.calls = listOf(ToolCall("short", run.route, """{"mentions":["b"],"parts":[$imagePart]}"""))
        }
        val result = run.run("""{"mentions":["b"],"parts":[{"type":"text","text":$expanded},$imagePart]}""")
        assertEquals(2, run.requests)
        assertEquals(listOf(peer.id), run.approvals.single().mentions)
        assertEquals(1, run.writes)
        assertEquals(listOf(photo), room.result(listOf(result)).attachments)
        assertTrue(run.events.none { it is AgentRunEvent.ToolFinished })
    }

    @Test fun prematureMediaDoesNotSettlePendingWorkOrCreateAnExtraHistoryEntry() = runTest {
        val run = Run()
        val work = object : TurnToolWork {
            override var pending = true
            override val unconfirmed = false
            override fun recorded(receipt: AgentMessage) = error("unexpected tool receipt")
            override suspend fun settle(): List<AgentMessage> = error("premature settlement")
        }
        run.registry.register(object : AgentTool {
            override val definition = ToolDefinition("observe", "", buildJsonObject {}, readOnly = true)
            override val turnWork = work
            override suspend fun execute(arguments: JsonObject) = error("unexpected tool execution")
        })
        run.configure()
        run.correction = { request ->
            assertTrue(work.pending)
            assertEquals(0, run.approvals.size + run.writes + run.reads)
            assertEquals(ToolOutcomeStatus.FAILED, request.messages.last().toolStatus)
            assertEquals(run.route, request.messages.last().toolName)
            work.pending = false
        }
        val message = run.run()
        assertEquals(2, run.requests)
        assertEquals(1, run.approvals.size)
        assertEquals(listOf(photo, recording), message.attachments)
        assertEquals(message, run.events.filterIsInstance<AgentRunEvent.AssistantCommitted>().single().message)
        assertFalse(run.events.any { it is AgentRunEvent.ToolFinished })
    }

    @Test fun reviewRejectsAnAmbiguousSceneOrWrongSpeakerBeforePortraitAccess() {
        val scene = ExpressionApproval(image = camera.provider, imageHost = "images.example", selfReferences = 1,
            parts = listOf(ExpressionPart(ExpressionPart.IMAGE, "kitchen", listOf(SELF_SUBJECT, peer.id))))
        fun review(value: ExpressionApproval, author: String = speaker.id) = ExpressionApproval.review(
            AgentJson.encodeToJsonElement(value).jsonObject, listOf(speaker, peer), author)
        assertEquals(scene, review(scene))
        assertNull(review(scene, peer.id))
        assertNull(review(scene.copy(mentions = listOf(speaker.id))))
        assertNull(review(scene.copy(imageHost = "")))
        assertNull(review(scene.copy(parts = scene.parts + scene.parts)))
        assertNull(review(scene.copy(selfReferences = 2)))
        assertNull(review(scene.copy(parts = listOf(scene.parts.single().copy(subjects = listOf(peer.id, peer.id))))))
    }

    @Test fun friendPermissionCanBeStricterOrNarrowerThanGeneralChatApproval() = runTest {
        val image = """{"parts":[$imagePart]}"""
        for ((permission, mode, asks) in listOf(Triple(MediaPermission.ASK, ApprovalMode.AUTO, true),
            Triple(MediaPermission.ALLOW, ApprovalMode.ASK, false), Triple(MediaPermission.FOLLOW, ApprovalMode.ASK, true))) {
            val run = Run().apply { configure(profile.copy(expression = profile.expression.copy(images = permission))) }
            assertEquals(listOf(photo), run.run(image, mode).attachments)
            assertEquals(asks, run.approvals.isNotEmpty())
            assertEquals(1, run.writes)
        }
    }

    @Test fun disabledChannelsDoNotAdvertiseOrRunAndAnlasAlwaysRequiresConsent() = runTest {
        val off = Run().apply { configure(profile.copy(expression = profile.expression.copy(images = MediaPermission.DENY)),
            speech = TtsConfig()) }
        assertTrue(off.registry.definitions().isEmpty())
        val novel = Run().apply { configure(image = ImageGenConfig(provider = ImageGenProvider.NOVELAI, apiKey = "x")) }
        novel.run("""{"parts":[$imagePart]}""", ApprovalMode.AUTO)
        assertTrue(novel.approvals.single().surcharge)
        assertEquals(1, novel.reads)
    }
}
