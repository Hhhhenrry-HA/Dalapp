package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import com.henry.dalapp.contract.PROTOCOL
import com.henry.dalapp.contract.resident.Command
import com.henry.dalapp.contract.resident.WireImportTarget
import com.henry.dalapp.contract.resident.WireOutcome
import com.henry.dalapp.contract.resident.WirePhase
import com.henry.dalapp.contract.resident.WireRunView
import com.henry.dalapp.contract.resident.WireReasoningEffort
import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.contract.resident.WireApprovalMode
import com.henry.dalapp.contract.resident.WireLetter
import com.henry.dalapp.contract.resident.WirePendingState
import com.henry.dalapp.contract.resident.WireUserMessage
import com.henry.dalapp.storage.MailIntent
import com.henry.dalapp.storage.PrivateChat
import com.henry.dalapp.storage.TurnRef
import com.henry.dalapp.feature.providers.ProvidersViewModel
import com.henry.dalapp.session.UiMessages
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal class ProviderJourneyTest : ResidentFixture() {
    // Both fixture writers supply one line. The preceding instructions belong
    // to the model, not to the evidence or the dispatch address it returns.
    private fun JsonObject.singleLineNote(): String {
        check(string("role") == "user" && string("name") == "summary")
        return string("content").substringAfterLast('\n')
    }

    private suspend fun PrivateChat.finished(ref: TurnRef, phase: WirePhase = WirePhase.Answered) = withTimeout(10000) {
        val end = frames(ref).last()
        assertEquals(phase, end.phase)
        assertFalse(end.active)
        assertNull(end.inputToken)
        assertNull(end.draft)
        assertNull(end.review)
    }

    private suspend fun PhoneHome.ask(who: String, question: String): WireRunView {
        val chat = AndroidResident { this }.chat
        val stamp = chat.page(who).stamp
        val request = java.util.UUID.randomUUID().toString()
        val run = chat.send(stamp, request, question, CompressionPreference())
        assertEquals(run, chat.lookup(who, request))
        return withTimeout(6_000) {
            chat.finished(TurnRef(who, run))
            val current = chat.status(who, run)
            assertEquals(WirePhase.Answered, current.phase)
            val page = chat.page(who)
            assertEquals(request, page.turns.single().lines.first().id)
            assertEquals(run, page.turns.single().version)
            val stale = runCatching { chat.send(stamp, java.util.UUID.randomUUID().toString(), question, CompressionPreference()) }.exceptionOrNull()
            assertTrue(stale is HomeFailure && stale.code == "stale")
            current
        }
    }

    private fun PhoneHome.sampleFile(owner: String, text: String): JsonObject {
        val target = recipient(owner)
        val project = command(Command.Project(target, "样稿")).jsonObject.string("id")
        val choice = command(Command.PrepareImport(target, project, "样稿.txt"))
        val version = command(Command.NewUpload(
            WireImportTarget.read(choice), text.encodeToByteArray().map { it.toInt() and 255 },
        )).jsonObject.getValue("id")
        return buildJsonObject { put("project", project); put("version", version) }
    }

    // The working assistant must keep its actual goal and provider through
    // multiple cuts. Losing either can leak the main chat or buy another run.
    @Test fun workDeliversAfterFoldingAndContinuesAfterReopen() = runBlocking {
        val main = ProviderModel(modelId = "same", contextLength = 8192, maxOutputTokens = 512,
            supportsVision = false, supportsReasoning = false)
        val writer = main.copy(id = "other", contextLength = 4096, maxOutputTokens = 256, supportsTools = false)
        val choices = CompressionPreference(autoCompactPercent = 70, compactionPresetId = writer.id)
        val secret = "只有主聊知道"
        val goal = "核对蓝色样稿，交回行号和原文"
        val finding = "第十九行：晴天"
        val text = finding + "材料。".repeat(3200)
        val correction = "再列一句出处"
        fun reply(value: String) = frame(buildJsonObject { put("content",value) }, "stop")
        val who = home(true).use { h ->
            val bridge = AndroidResident { h }
            val messages = UiMessages()
            val models = AssistantModels(bridge, messages)
            val vm = ProvidersViewModel(models, messages)
            val owner = models.create("小林")
            val talk = ProviderProfile(name="主聊",baseUrl="https://talk.invalid",apiKey="talk",models=listOf(main))
            vm.saveProfile(talk)
            vm.saveProfile(ProviderProfile(name="整理",baseUrl="https://fold.invalid",apiKey="fold",models=listOf(writer)))
            val saved = vm.uiState(owner).first().profiles.single { it.id == talk.id }
            vm.selectPreset(saved, saved.models.single(), owner, 0)
            val file = h.sampleFile(owner, text)
            respond = { upload ->
                val body = Json.parseToJsonElement(upload.body).jsonObject
                val history = body.getValue("messages").jsonArray.map { it.jsonObject }
                val last = history.last()
                when {
                    upload.url.startsWith("https://fold.invalid") -> reply(finding)
                    last.string("content") == secret -> tool("spawn_agent", buildJsonObject {
                        put("title", "查原件")
                        put("instruction", goal)
                    })
                    last.string("content") == goal -> tool("file_read", file)
                    last.string("content") == correction -> reply("来自样稿")
                    last["tool_call_id"]?.jsonPrimitive?.content == "call-spawn_agent" -> {
                        val receipt = Json.parseToJsonElement(last.string("content")).jsonObject
                        tool("wait_agent", buildJsonObject {
                            put("id", receipt.string("id"))
                            put("run", receipt.string("run"))
                        })
                    }
                    last["tool_call_id"]?.jsonPrimitive?.content == "call-wait_agent" -> {
                        val report = Json.parseToJsonElement(last.string("content")).jsonObject
                        reply("汇总：" + report.getValue("recent").jsonArray.single().jsonObject.string("text"))
                    }
                    last["name"]?.jsonPrimitive?.content == "summary" -> {
                        val note = last.singleLineNote()
                        check(note == finding)
                        reply(note)
                    }
                    else -> error("Unexpected worker request")
                }
            }
            val chat = bridge.chat
            val stamp = chat.page(owner).stamp
            val envelope = WireLetter(WireUserMessage("master", secret, emptyList(), System.currentTimeMillis()),
                stamp.selection, main.id, WireApprovalMode.Ask, later = false)
            val fresh = MailIntent.Send(owner, envelope)
            assertTrue(runCatching { chat.post(stamp.copy(policy = stamp.policy + 1), null, null, fresh, choices) }.exceptionOrNull() is HomeFailure)
            val failed = bridge.mail.pending(owner).single()
            assertEquals(WirePendingState.Failed, failed.state)
            assertEquals(envelope, failed.letter)
            val wrong = MailIntent.Retry(failed.copy(revision = failed.revision + 1))
            assertTrue(runCatching { chat.post(stamp, null, null, wrong, choices) }.exceptionOrNull() is HomeFailure)
            assertTrue(calls.isEmpty())
            val retry = MailIntent.Retry(failed)
            val admitted = chat.post(stamp, null, null, retry, choices)
            chat.finished(TurnRef(owner, admitted))
            assertTrue(runCatching { chat.post(stamp, null, null, retry, choices) }.exceptionOrNull() is HomeFailure)
            assertEquals("汇总：$finding", chat.page(owner).turns.single().lines.last().content)
            val job = chat.works(owner).items.single()
            val page = chat.work(owner, job.id)
            val lines = page.turns.single().lines
            assertEquals(goal, lines.first().content)
            assertTrue(lines.single { it.role == MessageRole.TOOL }.content.contains(text))
            assertEquals(finding, lines.last().content)
            owner
        }
        val before = calls.size
        home(false).use { h ->
            val phone = AndroidResident { h }
            val chat = phone.chat
            // No resending when Android lost the acknowledgement after the actual commit.
            assertTrue(phone.mail.pending(who).isEmpty())
            val page = chat.work(who, chat.works(who).items.single().id)
            assertEquals(before, calls.size)
            val letter = WireLetter(WireUserMessage("addition", correction, emptyList(), System.currentTimeMillis()),
                page.selection, main.id, WireApprovalMode.Ask, later = false)
            val checking = MailIntent.Send(page.work.address, letter)
            val stamp = chat.page(who).stamp
            assertTrue(runCatching { chat.post(stamp, null, null, checking, choices) }.exceptionOrNull() is HomeFailure)
            val wrong = page.copy(work = page.work.copy(id = page.work.id + 1))
            assertTrue(runCatching { chat.post(stamp, wrong, null, checking, choices) }.exceptionOrNull() is HomeFailure)
            assertEquals(before, calls.size)
            val run = chat.post(stamp, page, null, checking, choices)
            chat.finished(TurnRef(who, run, page.work.id))
            assertTrue(runCatching { chat.post(stamp, page, null, checking, choices) }.exceptionOrNull() is HomeFailure)
            assertTrue(phone.mail.pending(who).isEmpty())
            assertTrue(phone.mail.pending(page.work.address).isEmpty())
            assertEquals(run, chat.lookup(page.work, letter.message.id))
            assertEquals(run, chat.follow(page, "addition", correction, choices))
            val after = chat.work(who, page.work.id, limit = 1)
            assertEquals("来自样稿", after.turns.single().lines.last().content)
            val older = chat.work(who, page.work.id, before = checkNotNull(after.next))
            assertEquals(goal, older.turns.single().lines.first().content)
            assertEquals(1, chat.page(who).turns.size)
            chat.remove(after.work)
            assertTrue(chat.works(who).items.isEmpty())
        }
        val (folds, regular) = calls.partition { it.url.startsWith("https://fold.invalid") }
        assertTrue(folds.size > 1)
        folds.forEach {
            assertTrue(it.headers.contains("Bearer fold"))
            assertFalse(it.body.contains(secret))
            val body = Json.parseToJsonElement(it.body).jsonObject
            assertEquals(256L, body.number("max_tokens"))
            val records = body.getValue("messages").jsonArray
            assertEquals(goal, records.first { line -> line.jsonObject.string("role") == "user" }.jsonObject.string("content"))
        }
        assertEquals(6, regular.size)
        regular.forEach {
            assertTrue(it.url.startsWith("https://talk.invalid"))
            assertTrue(it.headers.contains("Bearer talk"))
            assertEquals(512L, Json.parseToJsonElement(it.body).jsonObject.number("max_tokens"))
        }
        val workers = regular.filterNot { it.body.contains(secret) }
        assertEquals(3, workers.size)
        workers.forEach {
            val records = Json.parseToJsonElement(it.body).jsonObject.getValue("messages").jsonArray
            assertEquals(goal, records.first { line -> line.jsonObject.string("role") == "user" }.jsonObject.string("content"))
        }
        assertTrue(workers.last().body.contains(correction))
        assertTrue(workers.last().body.contains(finding))
    }

    // A queued bubble is neither paid for nor delivered. Stopping and
    // reopening must keep its text and require an explicit new attempt.
    @Test fun stoppedQueueStaysWithItsWindowUntilExplicitRetry() = runBlocking {
        val model = ProviderModel(modelId = "local", supportsTools = false, supportsReasoning = false)
        val settings = CompressionPreference()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val next = "下一轮再查上海"
        val who = home(true).use { h ->
            val phone = AndroidResident { h }
            val messages = UiMessages()
            val models = AssistantModels(phone, messages)
            val vm = ProvidersViewModel(models, messages)
            val id = models.create("天气")
            vm.saveProfile(ProviderProfile(name = "工作", baseUrl = "https://talk.invalid", models = listOf(model)))
            val profile = vm.uiState(id).first().profiles.single()
            vm.selectPreset(profile, profile.models.single(), id, 0)
            respond = {
                entered.complete(Unit)
                check(release.await(15, TimeUnit.SECONDS))
                frame(buildJsonObject { put("content", "迟到的回答") }, "stop")
            }
            val chat = phone.chat
            val stamp = chat.page(id).stamp
            val run = chat.send(stamp, "weather", "查天气", settings)
            val ref = TurnRef(id, run)
            try {
                withTimeout(10000) { entered.await() }
                val frame = chat.frames(ref).first()
                val letter = WireLetter(WireUserMessage(java.util.UUID.randomUUID().toString(), next, emptyList(), System.currentTimeMillis()),
                    stamp.selection, model.id, WireApprovalMode.Ask, during = run.toString(), later = true)
                val mail = phone.mail
                val queued = MailIntent.Send(id, letter)
                assertEquals(run, chat.post(stamp, null, frame, queued, settings))
                assertTrue(runCatching { chat.post(stamp, null, frame, queued, settings) }.exceptionOrNull() is HomeFailure)
                assertEquals(WirePendingState.Checking, mail.pending(id).single().state)
                assertTrue(runCatching { chat.post(stamp, null, null, queued, settings) }.exceptionOrNull() is HomeFailure)
                chat.stop(id, run)
            } finally {
                release.countDown()
            }
            // The previous request did reach the provider. Disconnecting
            // cannot determine its charge, unlike the unsent queued letter.
            chat.finished(ref, WirePhase.Unconfirmed)
            id
        }
        respond = null
        home(false).use { h ->
            val phone = AndroidResident { h }
            val chat = phone.chat
            val mail = phone.mail
            val failed = mail.pending(who).single()
            val stamp = chat.page(who).stamp
            assertEquals(WirePendingState.Failed, failed.state)
            assertEquals(next, failed.letter.message.content)
            assertEquals(1, calls.size)
            val retry = MailIntent.Retry(failed)
            repeat(2) {
                assertTrue(runCatching { chat.post(stamp, null, null, retry, settings) }.exceptionOrNull() is HomeFailure)
            }
            val waiting = mail.pending(who).single()
            assertEquals(WirePendingState.Failed, waiting.state)
            assertEquals(next, waiting.letter.message.content)
            val previous = chat.lookup(who, "weather")
            val operation = chat.status(who, previous).operations.single()
            assertEquals(WireOutcome.Unknown, operation.outcome)
            chat.reconcile(who, previous, operation.id, "sample weather receipt") { true }
            assertEquals(1, calls.size)
            val run = chat.post(chat.page(who).stamp, null, null, MailIntent.Retry(waiting), settings)
            chat.finished(TurnRef(who, run))
            assertTrue(mail.pending(who).isEmpty())
            assertEquals(run, chat.lookup(who, failed.id))
            assertEquals(next, chat.page(who).turns.first().lines.first().content)
            assertEquals(2, calls.size)
        }
    }

    // Both sides fold. A writer that omits every identifier must not make
    // the caller buy another worker or retrieve a later, unrelated attempt.
    @Test fun primaryCollectsTheExactDispatchEvenWhenTheWriterForgetsItsAddress() = runBlocking {
        home(true).use { h ->
            val phone = AndroidResident { h }
            val messages = UiMessages()
            val models = AssistantModels(phone, messages)
            val vm = ProvidersViewModel(models, messages)
            val who = models.create("小林")
            val model = ProviderModel(modelId = "same", contextLength = 8192, maxOutputTokens = 512,
                supportsVision = false, supportsReasoning = false)
            vm.saveProfile(ProviderProfile(name = "工作", baseUrl = "https://talk.invalid", apiKey = "sample", models = listOf(model)))
            val profile = vm.uiState(who).first().profiles.single()
            vm.selectPreset(profile, profile.models.single(), who, 0)
            val file = h.sampleFile(who, "蓝色样稿。".repeat(2200))
            val job = "核对样稿的颜色，交回原句"
            val question = "分开检查，等它交稿后再回答"
            val result = "原文为蓝色样稿。"
            fun reply(value: String) = frame(buildJsonObject { put("content", value) }, "stop")
            respond = { request ->
                val body = Json.parseToJsonElement(request.body).jsonObject
                val history = body.getValue("messages").jsonArray.map { it.jsonObject }
                val last = history.last()
                when {
                    body["tools"]?.jsonArray.isNullOrEmpty() -> reply("核对结果是蓝色。")
                    last.string("content") == question -> tool("spawn_agent", buildJsonObject {
                        put("title", "查原件"); put("instruction", job)
                    })
                    last.string("content") == job ||
                        last["tool_call_id"]?.jsonPrimitive?.content == "call-spawn_agent" -> tool("file_read", file)
                    last["name"]?.jsonPrimitive?.content == "summary" -> {
                        if (history.any { it["content"]?.jsonPrimitive?.content == question }) {
                            val note = Json.parseToJsonElement(last.singleLineNote()).jsonObject
                            tool("wait_agent", note.getValue("assignments").jsonArray.single().jsonObject)
                        } else reply(result)
                    }
                    else -> {
                        val report = Json.parseToJsonElement(last.string("content")).jsonObject
                        reply("收到：" + report.getValue("recent").jsonArray.single().jsonObject.string("text"))
                    }
                }
            }
            h.ask(who, question)
            val chat = phone.chat
            val worker = chat.works(who).items.single()
            assertEquals(result, chat.work(who, worker.id).turns.single().lines.last().content)
            val lines = chat.page(who).turns.single().lines
            val collected = lines.flatMap { it.toolCalls }.single { it.name == "wait_agent" }
            val address = Json.parseToJsonElement(collected.argumentsJson).jsonObject
            assertEquals(worker.id.toString(), address.string("id"))
            assertEquals(worker.run.toString(), address.string("run"))
            assertEquals("收到：$result", lines.last().content)
        }
    }

    // Same model name, different accounts. A summary may never buy a request
    // from the wrong service or forward the new, still private question.
    @Test fun conversationAndCompactionUseTheOwnersActualChoices() = runBlocking {
        // The editor's smallest effective context is 4096. The first turn must
        // fit the chat model but exceed the writer's real input allowance.
        val talk = ProviderModel(modelId = "same", contextLength = 8192, maxOutputTokens = 512,
            supportsTools = false, supportsVision = false, supportsReasoning = false)
        val write = ProviderModel(modelId = "same", contextLength = 4096, maxOutputTokens = 256,
            supportsTools = false, supportsVision = false, supportsReasoning = false)
        val main = ProviderProfile(name = "工作", baseUrl = "https://main.invalid",
            apiKey = "main-sample", models = listOf(talk))
        val summaries = ProviderProfile(name = "整理", baseUrl = "https://summary.invalid",
            apiKey = "summary-sample", models = listOf(write))
        val choices = CompressionPreference(autoCompactPercent = 70, compactionPresetId = write.id)
        val first = "文件的原始约定。".repeat(740)
        val next = "只交给主模型处理。".repeat(262)
        val who = home(true).use { h ->
            val bridge = AndroidResident { h }
            val messages = UiMessages()
            val models = AssistantModels(bridge, messages)
            val vm = ProvidersViewModel(models, messages)
            val owner = models.create("小林")
            vm.saveProfile(main)
            vm.saveProfile(summaries)
            val saved = vm.uiState(owner).first().profiles.single { it.id == main.id }
            vm.selectPreset(saved, saved.models.single(), owner, 0)
            val chat = bridge.chat
            for ((id, question) in listOf("original" to first, "follow" to next)) {
                val run = chat.send(chat.page(owner).stamp, id, question, choices)
                chat.finished(TurnRef(owner, run))
            }
            assertEquals("收到", chat.page(owner).checkpoint?.text)
            owner
        }
        val before = calls.size
        assertTrue(before >= 4)
        assertTrue(calls.first().url.startsWith(main.baseUrl))
        assertTrue(calls.last().url.startsWith(main.baseUrl))
        assertTrue(calls.last().body.contains(next))
        assertFalse(calls.last().body.contains(first))
        calls.subList(1, before - 1).forEach { upload ->
            assertTrue(upload.url.startsWith(summaries.baseUrl))
            assertTrue(upload.headers.contains("Bearer summary-sample"))
            assertFalse(upload.body.contains("只交给主模型"))
            assertEquals(256, Json.parseToJsonElement(upload.body).jsonObject.getValue("max_tokens").jsonPrimitive.int)
        }
        home(false).use { h ->
            val chat = AndroidResident { h }.chat
            val page = chat.page(who)
            assertEquals("收到", page.checkpoint?.text)
            assertEquals(first, page.turns.last().lines.first().content)
            assertEquals(next, page.turns.first().lines.first().content)
            assertEquals(before, calls.size)
            val off = choices.copy(autoCompactPercent = 0)
            val latest = "只保留在最新一轮"
            chat.finished(TurnRef(who, chat.send(page.stamp, "newest", latest, off)))
            val seen = chat.page(who)
            val run = chat.compact(seen.stamp, "manual", off)
            chat.finished(TurnRef(who, run), WirePhase.Compacted)
            assertEquals(run, chat.compact(seen.stamp, "manual", off))
            assertEquals(before + 2, calls.size)
            val writer = calls.last()
            assertTrue(writer.url.startsWith(summaries.baseUrl))
            assertTrue(writer.body.contains(next))
            assertFalse(writer.body.contains(latest))
            assertFalse(writer.body.contains(first))
            assertEquals(seen.turns, chat.page(who).turns)
        }
        home(false).use { h ->
            val chat = AndroidResident { h }.chat
            val page = chat.page(who)
            assertEquals(page.turns[1].seq, page.checkpoint?.through)
            assertEquals(WirePhase.Compacted, chat.status(who, chat.lookup(who, "manual")).phase)
            assertEquals(before + 2, calls.size)
        }
    }

    // An edit or a reopened chat must never send to the wrong provider or lose
    // the user's parameters. Cost: disclosure and billing on the wrong account.
    @Test fun originalCallbacksPreserveModelAndRecipient() = runBlocking {
        val shared = ProviderModel(modelId = "same", displayName = "聊天")
        val first = ProviderProfile(name = "工作", baseUrl = "https://first.invalid", apiKey = "sample", models = listOf(shared))
        val other = ProviderModel(
            modelId = "same", displayName = "写报告", temperature = 0.375, contextLength = 4096,
            supportsVision = false, supportsReasoning = false, supportsTools = false,
            reasoningLevel = ReasoningLevel.HIGH, maxOutputTokens = 600,
        )
        val second = ProviderProfile(
            name = "个人", baseUrl = "https://second.invalid", apiKey = "fixture",
            models = listOf(ProviderModel(modelId = "third"), other),
        )
        val question = "整理会议纪要".repeat(380)
        val messages = UiMessages()
        fun PhoneHome.models() = AssistantModels(AndroidResident { this }, messages)
        fun AssistantModels.editor() = ProvidersViewModel(this, messages)
        lateinit var a: String
        lateinit var b: String
        home(true).use { h ->
            val models = h.models()
            val vm = models.editor()
            a = models.create("小林")
            assertTrue(vm.uiState().first().profiles.isEmpty())
            vm.saveProfile(first)
            val only = vm.uiState().first()
            val savedFirst = only.profiles.single()
            assertNull(only.activePresetId)
            assertNull(vm.uiState(a).first().activePresetId)
            // A normal client cannot construct this invalid command. Send a malformed
            // copy over the same JNI session to verify rejection at the Rust boundary.
            val select = Command.ChoosePreset(h.recipient(a), 0, first.id, 1, shared.modelId)
            val noChat = buildJsonObject {
                put("protocol", PROTOCOL)
                put("home", select.target.home)
                put("intent", JsonObject((select.wire() - "target") + ("scope" to JsonPrimitive("default"))))
            }
            val session = PhoneHome::class.java.declaredFields.single { it.type == ResidentSession::class.java }
                .apply { isAccessible = true }.get(h) as ResidentSession
            val rejected = Json.parseToJsonElement(session.exchange(noChat.toString().encodeToByteArray()).decodeToString())
            assertEquals("invalid", rejected.jsonObject.string("error"))
            assertFalse("ok" in rejected.jsonObject)
            assertNull(vm.uiState(a).first().activePresetId)
            vm.selectPreset(savedFirst, shared, a, 0)
            b = models.create("小林")
            assertEquals(shared.id, vm.uiState(a).first().activePresetId)
            assertNull(vm.uiState(b).first().activePresetId)
            vm.selectPreset(savedFirst, shared, b, 0)
            val before = vm.uiState(a).first().selectionRevision
            h.command(Command.ChooseEffort(h.recipient(b), h.selection(b).revision, WireReasoningEffort.Xhigh))
            assertEquals(ReasoningLevel.AUTO, h.selection(a).effort)
            assertEquals(ReasoningLevel.XHIGH, h.selection(b).effort)
            assertEquals(before, h.selection(a).revision)
            val newLevel = shared.copy(reasoningLevel = ReasoningLevel.LOW)
            vm.selectPreset(savedFirst.copy(models = listOf(newLevel)), newLevel, b, h.selection(b).revision)
            assertEquals(ReasoningLevel.AUTO, h.selection(a).effort)
            assertEquals(ReasoningLevel.XHIGH, h.selection(b).effort)
            val oldScreen = h.selection(a).revision
            vm.saveProfile(second)
            val chosen = vm.uiState().first().profiles.single { it.id == second.id }
            vm.selectPreset(chosen, other, a, oldScreen)
            assertTrue(runCatching { vm.selectPreset(chosen, other, a, oldScreen) }.isFailure)
            assertNull(vm.uiState().first().activePresetId)
            assertEquals(shared.id, vm.uiState(b).first().activePresetId)
            assertTrue(calls.isEmpty())
            val selected = vm.uiState(a).first()
            assertEquals(other.id, selected.activePresetId)
            val stored = selected.profiles.single { it.id == second.id }
            assertEquals(second.models, stored.models)
            failWrite = true
            val failed = runCatching { vm.saveProfile(stored.copy(apiKey = "rejected")) }.exceptionOrNull()
            assertTrue(failed is NativeBinding.Failure && failed.code == "storage")
            failWrite = false
            val receipt = h.ask(a, question)
            assertEquals(second.id, receipt.service)
            assertEquals(other.modelId, receipt.model)
            val sent = calls.single()
            assertEquals("https://second.invalid/v1/chat/completions", sent.url)
            assertTrue(sent.headers.contains("Bearer fixture"))
            val body = Json.parseToJsonElement(sent.body).jsonObject
            assertEquals("same", body.string("model"))
            assertEquals(600L, body.number("max_tokens"))
            assertEquals(0.375, body.getValue("temperature").jsonPrimitive.double, 0.0)
            assertTrue(sent.body.contains(question))
            assertFalse(sent.body.contains(other.displayName))
        }

        home(false).use { h ->
            val vm = h.models().editor()
            val resident = AndroidResident { h }
            val chat = resident.chat
            val lines = chat.page(a).turns.single().lines
            assertEquals(listOf(question, "收到"), lines.map { it.content })
            assertEquals(2200, lines.last().usage?.promptTokens)
            assertEquals(4, lines.last().usage?.completionTokens)
            assertTrue(chat.page(b).turns.isEmpty())
            assertEquals(ReasoningLevel.XHIGH, h.selection(b).effort)
            val selected = vm.uiState(a).first()
            assertEquals(other.id, selected.activePresetId)
            val stored = selected.profiles.single { it.id == second.id }
            assertEquals(second, stored.copy(updatedAt = second.updatedAt))
            val renamed = other.copy(modelId = "new-id", displayName = "周报")
            vm.saveProfile(stored.copy(models = listOf(renamed)))
            assertEquals(other.id, vm.uiState(a).first().activePresetId)
            val revised = vm.uiState(a).first().profiles.single { it.id == second.id }
            assertTrue(runCatching { vm.selectPreset(stored, other, a, h.selection(a).revision) }.isFailure)
            vm.saveProfile(revised.copy(models = emptyList()))
            assertNull(vm.uiState(a).first().activePresetId)
            assertEquals(shared.id, vm.uiState(b).first().activePresetId)
            val empty = vm.uiState().first().profiles.single { it.id == second.id }
            vm.saveProfile(empty.copy(models = listOf(other.copy(id = "different"))))
            assertNull(vm.uiState(a).first().activePresetId)
            assertTrue(runCatching { vm.deleteProfile(empty) }.isFailure)
            val back = vm.uiState().first().profiles.single { it.id == second.id }
            vm.selectPreset(back, back.models.single(), a, h.selection(a).revision)
            vm.deleteProfile(back)
            assertEquals(first.id, h.ask(b, "仅回复这条私聊").service)
            val outbound = calls.last()
            assertEquals("https://first.invalid/v1/chat/completions", outbound.url)
            // This generic provider supports up to high, not xhigh.
            assertEquals("high", Json.parseToJsonElement(outbound.body).jsonObject.string("reasoning_effort"))
            assertEquals(2, calls.size)
            val page = chat.page(b)
            val original = page.turns.single()
            val edited = chat.prepare(page.stamp, checkNotNull(original.version), "edit-on-phone", "就在上海查", CompressionPreference())
            assertEquals(WirePhase.Prepared, chat.status(b, edited).phase)
            assertTrue(runCatching { resident.deletePrivateHistory(b, page.stamp.history) }.isFailure)
            assertTrue(runCatching { chat.locate(page.stamp, original.seq) }.isFailure)
            val saved = chat.page(b, search = "沪")
            assertTrue(saved.turns.isEmpty())
            assertEquals("就在上海查", chat.locate(saved.stamp, original.seq).turns.single().lines.single().content)
        }
        home(false).use { h ->
            val vm = h.models().editor()
            assertNull(vm.uiState(a).first().activePresetId)
            assertEquals(first.id, vm.uiState().first().profiles.single().id)
            assertEquals(shared.id, vm.uiState(b).first().activePresetId)
            val resident = AndroidResident { h }
            val chat = resident.chat
            val saved = chat.page(b, search = "上海")
            val run = checkNotNull(saved.turns.single().version)
            assertEquals(WirePhase.Interrupted, saved.turns.single().phase)
            assertTrue(runCatching { chat.start(b, run) }.isFailure)
            assertTrue(chat.page(b, search = "仅回复").turns.isEmpty())
            assertEquals(2, calls.size)
            resident.deletePrivateHistory(b, saved.stamp.history)
            assertTrue(chat.page(b).turns.isEmpty())
            assertEquals(question, chat.page(a).turns.single().lines.first().content)
        }
    }
}
