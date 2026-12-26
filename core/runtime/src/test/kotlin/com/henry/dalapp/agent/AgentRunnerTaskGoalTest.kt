package com.henry.dalapp.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunnerTaskGoalTest {
    @Test fun laterToolFrameWithdrawsTheSameDraftBeforeStop() = runTest {
        val text = "First proposed answer"
        val verified = plan("done", met = true, status = "completed")
        val tool = ToolCall("read", "inspect", "{}")
        for (script in listOf(
            listOf(plan("start").copy(text = text, stopAfterTextThenCalls = true)),
            listOf(verified, Reply(text, listOf(tool), stopAfterTextThenCalls = true)),
        )) {
            val harness = RunScript(script)
            assertTrue(runCatching { harness.run() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            val preview = harness.drafts.single { it.content == text }
            val atStop = harness.drafts.last()
            assertEquals(preview.id, atStop.id)
            assertTrue(atStop.isStreaming && atStop.content.isEmpty() && atStop.thoughts.isEmpty() && atStop.toolCalls.isEmpty())
            assertTrue(deliveredBy(harness).isEmpty())
        }
    }

    @Test fun activeGoalContinuesAfterPrematureAnswersUntilItIsCompleted() = runTest {
        val final = "The quote is 45 yuan and still available."
        val pending = plan("start", met = false, stepStatus = "completed")
        val premature = (1..5).map { Reply("Premature delivery $it") }
        val verified = plan("verified", met = true, stepStatus = "completed", stepTitle = "Verify the final quote")
        val completed = plan("complete", met = true, status = "completed", stepStatus = "completed", stepTitle = "Verify the final quote")
        val harness = RunScript(listOf(pending) + premature.take(4) + listOf(verified, premature.last(), completed, Reply(final)))

        val result = harness.run()

        assertEquals(List(3) { ToolOutcomeStatus.SUCCEEDED }, harness.outcomes())
        assertDeliveredOnly(final, harness, result)
    }

    @Test fun sixthPrematureAnswerStopsAtTheContinuationLimitWithoutDelivering() = runTest {
        val harness = RunScript(listOf(plan("start")) + (1..6).map { Reply("Premature delivery $it") })

        val failure = runCatching { harness.run() }.exceptionOrNull()

        assertTrue(failure is UnfinishedGoal)
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED), harness.outcomes())
        assertEquals(emptyList<String>(), deliveredBy(harness))
        assertTrue(harness.drafts.all { it.content.isEmpty() })
        assertEquals(harness.expectedRequests, harness.requests)
    }

    @Test fun ordinaryPlanDoesNotRequireAllStepsToBeFinishedBeforeReturning() = runTest {
        val final = "Here are the available quotes."
        for (criteria in listOf<List<Pair<String, Boolean>>?>(null, emptyList())) {
            val harness = RunScript(listOf(plan("ordinary", criteria = criteria), Reply(final)))

            val result = harness.run()

            assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED), harness.outcomes())
            assertDeliveredOnly(final, harness, result)
        }
    }

    @Test fun waitingAndBlockedGoalsReturnWithUnmetCriteriaWhenAReasonIsRecorded() = runTest {
        for ((status, reason) in listOf(
            "waiting" to "Which city should I use to assess latency?",
            "blocked" to "The seller removed the offer before I could verify it.",
        )) {
            val harness = RunScript(listOf(
                plan("start", met = false),
                plan("missing-reason", met = false, status = status),
                Reply("Attempt without a reason"),
                plan("handoff", met = false, status = status, reason = reason),
                Reply(reason),
            ))

            val result = harness.run()

            assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SUCCEEDED),
                harness.outcomes())
            assertDeliveredOnly(reason, harness, result)
        }
    }

    private fun group(delivery: Boolean): GroupTurn {
        val members = listOf(GroupMember("a", "A", "phone"), GroupMember("b", "B", "server"))
        val start = GroupEvent(profile = GroupProfile("Team", members))
        val question = GroupEvent(text = "Check offers", mentions = listOf("a"))
        return GroupTurn(GroupInput(GroupThread("team", listOf(start, question)), "a", question.id),
            delivery = DeliverResponseConfig(enabled = delivery))
    }

    @Test fun aPeerQuestionEndsOnlyTheSpeakingTurnAndNeverReleasesUnverifiedWork() = runTest {
        val image = MessageAttachment(name = "chart.png", mimeType = "image/png", localPath = "chart", kind = AttachmentKind.IMAGE)
        val draw = object : AgentTool {
            override val definition = ToolDefinition(IMAGE_GENERATE_TOOL_NAME, "", buildJsonObject {}, readOnly = true)
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject) =
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}", attachments = listOf(image))
        }
        for (enabled in listOf(false, true)) for (status in listOf("active", "waiting", "blocked")) {
            val group = group(enabled)
            val body = if (enabled) "body" else "text"
            val ask = ToolCall("ask", group.replyToolName, """{"$body":"Can you check?","mentions":["b"]}""")
            val harness = RunScript(listOf(
                Reply(calls = listOf(ToolCall("draw", IMAGE_GENERATE_TOOL_NAME, "{}"))),
                plan("start", status = status, reason = "Missing price".takeUnless { status == "active" }),
                Reply("Draft", listOf(ask)),
            ), listOf(draw), group)
            val rows = harness.run(approve = { true })
            assertEquals(listOf("ask"), harness.approvals)
            assertEquals(status, rows.latestTaskPlan()?.status)
            assertEquals(GroupOutput("Can you check?", listOf("b"), group.input.triggerId), group.result(rows))
            assertTrue(rows.none { it.groupProgress() != null })
            assertEquals(null, recoveredGroupOutput(rows))
        }
    }

    @Test fun decliningAPeerQuestionCannotLeakItsTextOrRecipientsIntoTheNextReply() = runTest {
        val group = group(delivery = true)
        val ask = ToolCall("ask", group.replyToolName, """{"body":"Ask B","mentions":["b"]}""")
        val explanation = ToolCall("explain", group.replyToolName, """{"body":"Missing price"}""")
        val harness = RunScript(listOf(plan("hold", status = "blocked", reason = "Missing price"),
            Reply("Draft", listOf(ask)), Reply(calls = listOf(explanation))), group = group)
        val rows = harness.run()
        assertEquals(listOf("ask"), harness.approvals)
        assertEquals(ToolOutcomeStatus.SKIPPED, rows.single { it.toolCallId == "ask" }.toolStatus)
        assertEquals(GroupOutput("Missing price", emptyList(), group.input.triggerId), group.result(rows))
        assertTrue(rows.none { it.groupProgress() != null })
    }

    @Test fun groupApprovalMeasuresTheWholePreviewAndRawArgumentsWithoutTruncation() = runTest {
        for (enabled in listOf(false, true)) {
            val turn = group(enabled)
            val key = if (enabled) "body" else "text"
            val target = GroupOutput("", listOf("b"), turn.input.triggerId)
            val overhead = AgentJson.encodeToString(GroupOutput.serializer(), target).length
            val body = "x".repeat(ApprovalLimits.MAX_PREVIEW_CHARS - overhead)
            fun ask(id: String, text: String, length: Int = 0) = Reply(calls = listOf(ToolCall(id, turn.replyToolName,
                """{"$key":"$text","mentions":["b"]}""".padEnd(length))))
            val script = RunScript(listOf(
                ask("preview", body + "x"), ask("arguments", "Short", ApprovalLimits.MAX_ARGUMENT_CHARS + 1),
                ask("fits", body, ApprovalLimits.MAX_ARGUMENT_CHARS),
            ), group = turn)
            val rows = script.run(approve = { true })
            assertEquals(listOf("fits"), script.approvals)
            assertEquals(listOf("preview", "arguments"), rows.filter { it.toolStatus == ToolOutcomeStatus.FAILED }.map { it.toolCallId })
            assertEquals(target.copy(text = body), turn.result(rows))

            val automatic = group(enabled)
            val direct = RunScript(listOf(ask("auto", body + "x")), group = automatic)
            val sent = direct.run(mode = ApprovalMode.AUTO)
            assertTrue(direct.approvals.isEmpty())
            assertEquals(body + "x", automatic.result(sent).text)
        }
    }

    @Test fun handedBackGoalsKeepOnlyTheOriginalDeliveryReviewAndWrittenReply() = runTest {
        val read = ToolCall("read", DeliverResponseProtocol.READ_REQUIREMENTS_TOOL, "{}")
        val check = ToolCall("check", DeliverResponseProtocol.REQUEST_APPROVAL_TOOL, "{}")
        val send = ToolCall("send", DeliverResponseProtocol.DELIVER_RESPONSE_TOOL, """{"body":"Missing price"}""")
        for (status in listOf("waiting", "blocked")) for (turn in listOf(null, group(delivery = true))) {
            val delivery = turn?.replyTools() ?: createDeliverResponseTools(DeliverResponseConfig(true, "Check currency."))
            val hold = plan("hold", status = status, reason = "Missing price")
            val harness = RunScript(listOf(
                Reply(calls = hold.calls + read), Reply(calls = listOf(check)), Reply(calls = listOf(send)),
            ), if (turn == null) delivery else emptyList(), turn)
            val rows = harness.run()
            val expected = delivery.map { it.definition }.toSet()
            assertEquals(listOf(expected, expected), harness.offeredTools.drop(1).map { it.toSet() })
            assertEquals(List(4) { ToolOutcomeStatus.SUCCEEDED }, rows.mapNotNull { it.toolStatus })
            assertEquals(status, rows.latestTaskPlan()?.status)
            assertTrue(harness.approvals.isEmpty())
            if (turn != null) assertEquals(GroupOutput("Missing price", emptyList(), turn.input.triggerId), turn.result(rows))
        }
    }

    @Test fun aHandoffCannotBeUndoneByAnotherToolCallWithoutUserInput() = runTest {
        val waiting = plan("wait", status = "waiting", reason = "Which region should I check?")
        val resume = plan("resume")
        val sameBatch = RunScript(listOf(Reply(calls = waiting.calls + resume.calls), Reply("Which region?")))
        val result = sameBatch.run()
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED), sameBatch.outcomes())
        assertDeliveredOnly("Which region?", sameBatch, result)

        val nextBatch = RunScript(listOf(waiting, resume))
        assertTrue(runCatching { nextBatch.run() }.exceptionOrNull() is UnfinishedGoal)
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED), nextBatch.outcomes())
    }

    @Test fun planCannotBeCompletedByChangingItsGoalOrLoweringItsCriteria() = runTest {
        val original = listOf("Verify the current price" to false, "Confirm availability" to false)
        val verified = original.map { (title, _) -> title to true }
        val final = "The current price and stock were verified."
        val harness = RunScript(listOf(
            plan("start", criteria = original),
            plan("change-goal", goal = "Collect at least one listing", criteria = verified, status = "completed"),
            plan("omit-criteria", criteria = null, status = "completed"),
            plan("clear-criteria", criteria = emptyList(), status = "completed"),
            plan("reorder-criteria", criteria = verified.reversed(), status = "completed"),
            plan("drop-criterion", criteria = verified.take(1), status = "completed"),
            plan("replace-criterion", criteria = verified.take(1) + ("Find a seller" to true), status = "completed"),
            plan("unmet-criterion", criteria = verified.take(1) + original.last(), status = "completed"),
            Reply("Found a listing; done."),
            plan("verified", criteria = verified, status = "completed", stepStatus = "completed"),
            Reply(final),
        ))

        val result = harness.run()

        assertEquals(
            listOf(ToolOutcomeStatus.SUCCEEDED) + List(7) { ToolOutcomeStatus.FAILED } + ToolOutcomeStatus.SUCCEEDED,
            harness.outcomes(),
        )
        assertDeliveredOnly(final, harness, result)
    }

    @Test fun aReviewCannotApproveWorkAndOnlyTheVerifiedDeliveryIsPublished() = runTest {
        val delivery = DeliverResponseProtocol.DELIVER_RESPONSE_TOOL
        fun deliver(id: String) = ToolCall(id, delivery, """{"body":"$id"}""")
        val write = object : AgentTool {
            override val definition = ToolDefinition("write", "write", buildJsonObject {}, readOnly = false)
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult =
                error("Declined work must not run")
        }
        val final = plan("confirmed", met = true, status = "completed", stepStatus = "completed")
        val harness = RunScript(listOf(
            plan("start"),
            Reply(calls = listOf(deliver("early"))),
            Reply("Premature answer", listOf(ToolCall("write", "write", "{}"), deliver("mixed"))),
            Reply(calls = final.calls + deliver("verified")),
        ), createDeliverResponseTools(DeliverResponseConfig(enabled = true)) + write)

        val result = harness.run()
        assertEquals(listOf("write"), harness.approvals)
        assertEquals(ToolOutcomeStatus.SKIPPED, result.single { it.toolCallId == "write" }.toolStatus)
        assertEquals(ToolOutcomeStatus.FAILED, result.single { it.toolCallId == "mixed" }.toolStatus)
        val receipts = ToolReceipts(result)
        assertTrue(deliveredBy(harness).isEmpty())
        assertEquals(listOf("verified"), result.mapNotNull { DeliverResponseProtocol.deliveredBodyOrNull(it, receipts) })
        assertTrue(result.none { message -> message.toolCalls.any { it.id == "early" } })
        assertTrue(harness.drafts.none { draft -> draft.toolCalls.any { it.name == delivery } })
        assertEquals(harness.expectedRequests, harness.requests)
    }

    @Test fun mixedProgressAndFilesAreNotPublishedBeforeVerification() = runTest {
        val published = mutableListOf<String>()
        val product = object : AgentTool {
            override val definition = ToolDefinition(PRESENT_TOOL_NAME, "file", buildJsonObject {})
            override val deliversResult = true
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult {
                published += arguments.getValue("path").jsonPrimitive.content
                return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
            }
        }
        val read = object : AgentTool {
            override val definition = ToolDefinition("inspect", "inspect", buildJsonObject {})
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject) =
                ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}")
        }
        fun file(id: String) = ToolCall(id, PRESENT_TOOL_NAME, """{"path":"$id"}""")
        val harness = RunScript(listOf(
            Reply("First proposal", plan("start").calls),
            Reply("Mixed proposal", listOf(ToolCall("read", "inspect", "{}"))),
            Reply(calls = listOf(file("early"))),
            Reply(calls = plan("complete", met = true, status = "completed").calls + file("verified")),
            Reply("Delivered"),
        ), listOf(read, product))
        val result = harness.run()
        assertEquals(listOf("verified"), published)
        assertEquals(ToolOutcomeStatus.FAILED, result.single { it.toolCallId == "early" }.toolStatus)
        assertEquals(ToolOutcomeStatus.SUCCEEDED, result.single { it.toolCallId == "read" }.toolStatus)
        assertTrue(result.none { it.groupProgress() != null })
        assertTrue(harness.drafts.none { it.content in setOf("First proposal", "Mixed proposal") })
        assertDeliveredOnly("Delivered", harness, result)
    }

    @Test fun generatedProductsAreHeldUntilTheSameRunVerifiesThemWithoutRegenerating() = runTest {
        for (name in listOf(IMAGE_GENERATE_TOOL_NAME, GENERATE_SPEECH_TOOL)) {
            val file = if (name == IMAGE_GENERATE_TOOL_NAME)
                MessageAttachment(name = "a.png", mimeType = "image/png", localPath = "pic", kind = AttachmentKind.IMAGE)
            else MessageAttachment(name = "a.mp3", mimeType = "audio/mpeg", localPath = "voice", transcript = "Test")
            var generations = 0
            val generator = object : AgentTool {
                override val definition = ToolDefinition(name, name, buildJsonObject {}, readOnly = false)
                override fun requiresApproval(mode: ApprovalMode, arguments: kotlinx.serialization.json.JsonObject?) = false
                override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult {
                    generations++
                    return ToolExecutionResult(ToolOutcomeStatus.SUCCEEDED, "{}", attachments = listOf(file))
                }
            }
            val generate = Reply(calls = listOf(ToolCall("generate", name, "{}")))
            val done = plan("done", met = true, status = "completed")
            val blocked = RunScript(listOf(plan("begin"), generate, plan("block", status = "blocked", reason = "Missing input"),
                Reply("Need input")), listOf(generator))
            val earlier = blocked.run()
            val original = earlier.single { it.toolName == name }
            assertTrue(original.attachments.single().awaitingReview)
            assertTrue(original.forMediaDisplay().attachments.isEmpty())
            assertTrue(original.groupMedia().isEmpty())
            assertTrue(blocked.events.filterIsInstance<AgentRunEvent.ToolFinished>().all { it.reviewedMedia.isEmpty() })

            val verified = RunScript(listOf(plan("begin"), generate, plan("bad", status = "completed"), done, Reply("Done")), listOf(generator))
            val result = verified.run(earlier + AgentMessage(role = MessageRole.USER, content = "New request"))
            val receipts = verified.events.filterIsInstance<AgentRunEvent.ToolFinished>()
            val staged = receipts.single { it.message.toolName == name }.message
            assertTrue(staged.forMediaDisplay().attachments.isEmpty())
            val released = receipts.single { it.reviewedMedia.isNotEmpty() }
            assertEquals("done", released.message.toolCallId)
            assertEquals(setOf(staged.id), released.reviewedMedia)
            assertEquals(listOf(file), result.single { it.id == staged.id }.groupMedia())
            assertEquals(2, generations)
        }
    }

    @Test fun aWriteCannotBePreverifiedEvenWhenItComesLast() = runTest {
        val change = object : AgentTool {
            override val definition = ToolDefinition("change", "change", buildJsonObject {}, readOnly = false)
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject) = error("Not approved")
        }
        val done = plan("preverified", met = true, status = "completed")
        val harness = RunScript(listOf(plan("start"), Reply(calls = done.calls + ToolCall("write", "change", "{}")),
            Reply("Not ready"), plan("blocked", status = "blocked", reason = "Permission needed"), Reply("Permission needed")), listOf(change))
        val result = harness.run()
        assertEquals(ToolOutcomeStatus.FAILED, result.single { it.toolCallId == "preverified" }.toolStatus)
        assertEquals(listOf("write"), harness.approvals)
        assertDeliveredOnly("Permission needed", harness, result)
    }

    @Test fun omittingCriteriaOnTheFirstPlanFixesAnOrdinaryPlan() = runTest {
        val harness = RunScript(listOf(plan("ordinary", criteria = null), plan("late"), Reply("Done")))
        val result = harness.run()
        assertEquals(listOf(ToolOutcomeStatus.SUCCEEDED, ToolOutcomeStatus.FAILED), harness.outcomes())
        assertTrue(checkNotNull(result.latestTaskPlan()).criteria.isEmpty())
        assertDeliveredOnly("Done", harness, result)
    }

    @Test fun onlyAnAdmittedContinuationCanYieldAnActiveGoalWithoutPublishingAnAnswer() = runTest {
        val harness = RunScript(listOf(plan("start"), Reply("Provisional")))
        val result = harness.run(awaitingDelegations = { true })
        assertTrue(checkNotNull(result.latestTaskPlan()).needsReview)
        assertTrue(deliveredBy(harness).isEmpty())
        assertEquals(harness.expectedRequests, harness.requests)
    }

    @Test fun unconfirmedSettlementTakesPrecedenceWhenTheReviewLimitIsReached() = runTest {
        val work = object : TurnToolWork {
            override var pending = true
            override var unconfirmed = false
            override fun recorded(receipt: AgentMessage) = Unit
            override suspend fun settle(): List<AgentMessage> {
                pending = false
                unconfirmed = true
                return listOf(AgentMessage(role = MessageRole.TOOL, toolStatus = ToolOutcomeStatus.UNCONFIRMED))
            }
        }
        val command = object : AgentTool {
            override val definition = ToolDefinition("command", "command", buildJsonObject {})
            override val turnWork = work
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject) = error("Never replay")
        }
        val harness = RunScript(listOf(plan("start")) + List(6) { Reply("Premature") }, listOf(command))
        val failure = runCatching { harness.run() }.exceptionOrNull()
        assertTrue(failure is IncompleteToolWork && failure.unconfirmed)
        assertEquals(1, harness.events.filterIsInstance<AgentRunEvent.WorkFinished>().size)
        assertTrue(deliveredBy(harness).isEmpty())
    }

    @Test fun theFirstPlanRequiresAGoal() = runTest {
        val final = "Here is the quoted price."
        val harness = RunScript(listOf(
            plan("no-goal", goal = null, met = false),
            plan("with-goal", criteria = null),
            Reply(final),
        ))

        val result = harness.run()

        assertEquals(listOf(ToolOutcomeStatus.FAILED, ToolOutcomeStatus.SUCCEEDED), harness.outcomes())
        assertDeliveredOnly(final, harness, result)
    }

    @Test fun aVerifiedOccurrenceGuardsWritesAndTheOriginalGoalAcrossWindows() = runTest {
        val accepted = plan("verified", met = true, status = "completed", stepStatus = "completed")
        val call = accepted.calls.single()
        val history = listOf(AgentMessage(role = MessageRole.USER, content = "scheduled"),
            AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call)),
            AgentMessage(role = MessageRole.TOOL, content = call.argumentsJson, toolCallId = call.id,
                toolName = call.name, toolStatus = ToolOutcomeStatus.SUCCEEDED))
        val write = object : AgentTool {
            override val definition = ToolDefinition("write", "write", buildJsonObject {}, readOnly = false)
            override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult =
                error("No write before reopening the goal")
        }
        val after = listOf(Reply(calls = listOf(ToolCall("change", "write", "{}"))),
            plan("replace", goal = "Other goal"), plan("remove", criteria = null), Reply("Done"))
        for (park in listOf(false, true)) {
            val script = RunScript(if (park) after else listOf(accepted) + after, listOf(write))
            val rows = if (park) script.run(history, resumedPlan = checkNotNull(history.latestTaskPlan())) else script.run()
            assertTrue(script.approvals.isEmpty())
            assertEquals(List(3) { ToolOutcomeStatus.FAILED }, rows.filter { it.toolCallId in setOf("change", "replace", "remove") }.map { it.toolStatus })
            assertDeliveredOnly("Done", script, rows)
        }
    }

    @Test fun stoppingBeforeDispatchIsNotALostWriteAndAnUnknownReceiptEndsTheBatch() = runTest {
        for (phase in listOf("approval", "guard", "dispatch", "unknown", "thrown", "confirmed")) {
            val lost = phase == "unknown" || phase == "thrown"
            var writes = 0
            val effects = TurnEffects()
            val tool = object : AgentTool {
                override val definition = ToolDefinition("write", "write", buildJsonObject {}, readOnly = false)
                override suspend fun prepare(arguments: kotlinx.serialization.json.JsonObject) =
                    PreparedTool { execute(arguments) }.beforeDispatch(ToolExecutionResult(ToolOutcomeStatus.FAILED, "{}")) {
                        if (phase == "guard") throw kotlinx.coroutines.CancellationException()
                        true
                    }
                override suspend fun execute(arguments: kotlinx.serialization.json.JsonObject): ToolExecutionResult {
                    writes++
                    if (phase == "dispatch") throw kotlinx.coroutines.CancellationException()
                    if (phase == "thrown") throw java.io.IOException()
                    return ToolExecutionResult(if (phase == "unknown") ToolOutcomeStatus.UNCONFIRMED else ToolOutcomeStatus.SUCCEEDED, "{}")
                }
            }
            val calls = listOf(ToolCall("first", "write", "{}")) +
                if (lost) listOf(ToolCall("second", "write", "{}")) else emptyList()
            val script = RunScript(listOf(Reply(calls = calls), Reply("Done")), listOf(tool))
            val result = runCatching { script.run(effects = effects, approve = {
                if (phase == "approval") throw kotlinx.coroutines.CancellationException()
                true
            }) }
            assertEquals(if (phase == "approval" || phase == "guard") 0 else 1, writes)
            assertEquals(phase == "dispatch" || lost, effects.unconfirmed)
            when (phase) {
                "confirmed" -> assertDeliveredOnly("Done", script, result.getOrThrow())
                "unknown", "thrown" -> {
                    assertTrue((result.exceptionOrNull() as? IncompleteToolWork)?.unconfirmed == true)
                    assertEquals(1, script.requests)
                    assertEquals(listOf(ToolOutcomeStatus.UNCONFIRMED, ToolOutcomeStatus.FAILED),
                        script.events.filterIsInstance<AgentRunEvent.ToolFinished>().map { it.message.toolStatus })
                    assertTrue(deliveredBy(script).isEmpty())
                }
                else -> assertTrue(result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            }
        }
    }

    @Test fun anOldActivePlanReceiptDoesNotRequireContinuationInANewRun() = runTest {
        val oldCall = plan("old-plan", goal = "Find last month's listings", status = "active").calls.single()
        val oldHistory = listOf(
            AgentMessage(role = MessageRole.USER, content = "Find last month's listings."),
            AgentMessage(role = MessageRole.ASSISTANT, content = "", toolCalls = listOf(oldCall)),
            AgentMessage(role = MessageRole.TOOL, content = oldCall.argumentsJson, toolName = oldCall.name,
                toolCallId = oldCall.id, toolStatus = ToolOutcomeStatus.SUCCEEDED),
        )
        val final = "19 × 3 = 57."
        val harness = RunScript(listOf(Reply(final)))

        val result = harness.run(oldHistory + AgentMessage(role = MessageRole.USER, content = "What is 19 × 3?"))

        assertEquals(emptyList<ToolOutcomeStatus>(), harness.outcomes())
        assertDeliveredOnly(final, harness, result)
    }

    private fun deliveredBy(harness: RunScript): List<String> =
        harness.events.filterIsInstance<AgentRunEvent.AssistantCommitted>()
            .map { it.message.content }.filter { it.isNotBlank() }

    private fun assertDeliveredOnly(expected: String, harness: RunScript, returned: List<AgentMessage>) {
        assertEquals(listOf(expected), deliveredBy(harness))
        assertEquals(listOf(expected), returned.filter { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
            .map { it.content })
        assertEquals(harness.expectedRequests, harness.requests)
    }

    private fun plan(
        id: String,
        goal: String? = "Compare purchasable VPS offers",
        met: Boolean = false,
        criteria: List<Pair<String, Boolean>>? = listOf("Verify the current price" to met),
        status: String? = null,
        reason: String? = null,
        stepStatus: String = "in_progress",
        stepTitle: String = "Compare listings",
    ): Reply = Reply(calls = listOf(ToolCall(id, TASK_PLAN_TOOL_NAME, buildJsonObject {
        goal?.let { put("goal", it) }
        status?.let { put("status", it) }
        reason?.let { put("reason", it) }
        criteria?.let { list ->
            putJsonArray("criteria") {
                list.forEach { (title, met) -> addJsonObject { put("title", title); put("met", met) } }
            }
        }
        putJsonArray("steps") {
            addJsonObject { put("title", stepTitle); put("status", stepStatus) }
        }
    }.toString())))

    private data class Reply(
        val text: String = "", val calls: List<ToolCall> = emptyList(),
        val stopAfterTextThenCalls: Boolean = false,
    )

    private class RunScript(
        private val replies: List<Reply>, private val tools: List<AgentTool> = emptyList(), private val group: GroupTurn? = null,
    ) {
        val drafts = mutableListOf<AgentMessage>()
        val offeredTools = mutableListOf<List<ToolDefinition>>()
        val approvals = mutableListOf<String>()
        val events = mutableListOf<AgentRunEvent>()
        var requests = 0
            private set
        val expectedRequests get() = replies.size

        suspend fun run(
            history: List<AgentMessage> = listOf(AgentMessage(role = MessageRole.USER, content = "Compare VPS offers.")),
            awaitingDelegations: suspend () -> Boolean = { false },
            effects: TurnEffects = TurnEffects(),
            resumedPlan: TaskPlan? = null,
            mode: ApprovalMode = ApprovalMode.ASK,
            approve: () -> Boolean = { false },
        ): List<AgentMessage> {
            val adapter = object : LlmAdapter {
                override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
                    offeredTools += request.tools
                    val reply = replies.getOrNull(requests++) ?: throw AssertionError("Unexpected request after handoff")
                    if (reply.stopAfterTextThenCalls) onDraft(StreamDraft(text = reply.text))
                    onDraft(StreamDraft(text = reply.text, provisionalToolCalls = reply.calls))
                    if (reply.stopAfterTextThenCalls) throw kotlinx.coroutines.CancellationException()
                    return LlmChatResult(reply.text, toolCalls = reply.calls,
                        requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "mock"))
                }

                override suspend fun fetchModels(preset: ModelPreset): List<String> = emptyList()
            }
            return AgentRunner(adapter).run(
                preset = ModelPreset(name = "Test", model = "mock"),
                systemPrompt = "",
                initialHistory = history,
                toolRegistry = ToolRegistry(listOf(TaskPlanTool) + tools + group?.replyTools().orEmpty(), group = group),
                approvalMode = mode,
                approvalRequester = object : ApprovalRequester {
                    override suspend fun requestApproval(call: ToolCall, tool: ToolDefinition): Boolean {
                        approvals += call.id
                        return approve()
                    }
                },
                awaitingDelegations = awaitingDelegations, effects = effects, resumedPlan = resumedPlan,
                onStreamDraft = { drafts += it },
                onEvent = { events += it },
            )
        }

        fun outcomes(): List<ToolOutcomeStatus?> = events.filterIsInstance<AgentRunEvent.ToolFinished>()
            .map { it.message }.filter { it.toolName == TASK_PLAN_TOOL_NAME }.map { it.toolStatus }
    }
}
