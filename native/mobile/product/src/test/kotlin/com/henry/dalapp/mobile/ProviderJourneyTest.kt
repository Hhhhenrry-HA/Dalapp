package com.henry.dalapp.mobile

import com.henry.dalapp.agent.*
import com.henry.dalapp.storage.ConversationSummary
import com.henry.dalapp.storage.WorkSignal
import com.henry.dalapp.storage.WorkThread
import com.henry.dalapp.storage.Delivery
import com.henry.dalapp.storage.Letter
import com.henry.dalapp.storage.MailEvent
import com.henry.dalapp.feature.providers.ProvidersViewModel
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.UiMessages
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProviderJourneyTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val data = mutableMapOf<String, ByteArray>()
    private var failWrite = false
    private val calls = CopyOnWriteArrayList<Upload>()

    private class Upload(val url: String, val headers: String, val body: String)

    private val http = object : HttpChannel {
        override fun supports(url: ByteArray) = true
        override fun open(method: ByteArray, url: ByteArray, headers: ByteArray, body: ByteArray, proxy: ByteArray?): HttpChannel.Stream {
            calls.add(Upload(url.decodeToString(), headers.decodeToString(), body.decodeToString()))
            val response = if (method.decodeToString() == "GET") {
                """{"data":[{"id":"same"}]}"""
            } else {
                """data: {"id":"one","choices":[{"index":0,"delta":{"content":"收到"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2200,"completion_tokens":4}}

data: [DONE]

"""
            }.encodeToByteArray()
            return object : HttpChannel.Stream {
                var offset = 0
                override fun status() = 200
                override fun read(maxBytes: Int): ByteArray? {
                    if (offset == response.size) return null
                    val end = minOf(offset + maxBytes, response.size)
                    return response.copyOfRange(offset, end).also { offset = end }
                }
                override fun cancel() = Unit
                override fun close() = Unit
            }
        }
    }

    private fun home(create: Boolean) = PhoneHome(
        File(folder.root, "home"), owner.copyOf(), create,
        ProfileSlots(
            { data[it.decodeToString()]?.copyOf() },
            { key, payload ->
                data[key.decodeToString()] = payload.copyOf()
                if (failWrite) throw IOException()
            },
            { data.remove(it.decodeToString()) },
            { id -> data.keys.removeAll { it.substringBefore('\u0000') == id } },
        ),
        { null }, http,
    )

    // Lost messages and duplicate billable requests: acceptance belongs to one original address and attempt.
    @Test fun outboxRecoversEveryBubbleAndRefusesLateReceipts() = runBlocking {
        val first = Letter(AgentMessage(role = MessageRole.USER, content = "按原样再做一份"), "record", 5, ApprovalMode.ASK)
        val second = first.copy(message = first.message.copy(id = java.util.UUID.randomUUID().toString()))
        val target = "host:A:B"
        val pending = home(true).use { opened ->
            val mail = AndroidResident { opened }.mail
            val entry = mail.save(target, first)
            assertEquals(entry, mail.save(target, first))
            assertTrue(runCatching { mail.save("host:A:C", first) }.exceptionOrNull() is HomeFailure)
            val sent = mail.move(mail.move(entry, MailEvent.DETACHED), MailEvent.DISPATCH)
            mail.save(target, second)
            sent
        }
        home(false).use { opened ->
            val mail = AndroidResident { opened }.mail
            val records = mail.read(target)
            assertEquals(listOf(first, second), records.map { it.letter })
            assertTrue(mail.read("host:A:C").isEmpty())
            assertEquals(pending, records.first())
            assertEquals(Delivery.CHECKING, pending.state)
            assertTrue(runCatching { mail.move(pending, MailEvent.RETRY) }.exceptionOrNull() is HomeFailure)
            assertTrue(runCatching { mail.remove(pending) }.exceptionOrNull() is HomeFailure)
            val retry = mail.move(mail.move(pending, MailEvent.FAILED), MailEvent.RETRY)
            val active = mail.move(retry, MailEvent.DISPATCH)
            assertTrue(runCatching { mail.move(pending, MailEvent.ACCEPTED) }.exceptionOrNull() is HomeFailure)
            val accepted = mail.move(active, MailEvent.ACCEPTED)
            assertTrue(runCatching { mail.move(accepted, MailEvent.RETRY) }.exceptionOrNull() is HomeFailure)
            mail.remove(accepted)
            assertEquals(second, mail.read(target).single().letter)
            mail.retire(target)
            assertTrue(mail.read(target).isEmpty())
            assertTrue(calls.isEmpty())
        }
    }

    // A stopped or reopened worker must not impersonate another job, replay a charge or lose a commission.
    @Test fun workersKeepTheirOriginalRequestsAndSeparateLeases() = runBlocking {
        val model = ProviderModel(modelId = "work")
        val provider = ProviderProfile(name = "工作", baseUrl = "https://work.invalid", models = listOf(model))
        fun text(value: String) = AgentMessage(role = MessageRole.USER, content = value)
        lateinit var a: ConversationSummary
        lateinit var b: ConversationSummary
        lateinit var main: WorkThread
        lateinit var peer: WorkThread
        val first = text("核对蓝色样品").copy(createdAt = 3L)
        val pendingFile = folder.newFile("sample.txt").apply { writeText("原稿") }
        val supplement = Letter(text("见附件").copy(attachments = listOf(
            MessageAttachment(name = pendingFile.name, mimeType = "text/plain", localPath = pendingFile.path),
        )), model.id, 1, ApprovalMode.ASK)
        home(true).use { h ->
            val bridge = AndroidResident { h }
            val messages = UiMessages()
            val models = AssistantModels(bridge, messages)
            val vm = ProvidersViewModel(models, GenerationState(), messages)
            vm.saveProfile(provider)
            suspend fun create(name: String): ConversationSummary {
                val id = models.create(name)
                vm.selectPreset(vm.uiState().first().profiles.single(), model, id, 0)
                return ConversationSummary(id, name, model.id, ReasoningLevel.AUTO, ApprovalMode.ASK,
                    1, 1, true, modelRevision = h.selection(id).revision)
            }
            a = create("甲")
            b = create("乙")
            val jobs = bridge.engine.jobs
            main = jobs.start(a, "颜色", first)
            val other = jobs.start(a, "尺寸", text("核对尺寸"))
            peer = jobs.start(b, "核对", text("原封不动的委托\n第二行").copy(
                delegationSource = DelegationSource("letter", a.id, "甲", DelegationDevice.PHONE)))
            assertEquals(setOf(main.id, other.id, peer.id), jobs.list(a.id).map { it.id }.toSet())
            assertEquals(peer, jobs.list(b.id).single())
            assertTrue(jobs.search(b.id,"蓝色").isEmpty())
            assertTrue(jobs.search(a.id,"原封").isEmpty())
            assertEquals(peer.id, jobs.search(b.id,"原封").single().job)
            assertTrue(runCatching { jobs.read(peer.copy(owner=a.id)) }.isFailure)
            jobs.edit(main, com.henry.dalapp.storage.LocalDraft(main.id, "下一条", emptyList()), "share-A")
            bridge.mail.save(main.id, supplement)
            assertTrue(jobs.list(b.id, pendingOnly = true).isEmpty())
            jobs.signal(main, WorkSignal.APPROVAL)
            assertTrue(runCatching { jobs.follow(main, a, text("新请求")) }.isFailure)
            assertTrue(runCatching { jobs.signal(other.copy(run=main.run), WorkSignal.STOP) }.isFailure)
            jobs.signal(other, WorkSignal.STOP)
            jobs.signal(other, WorkSignal.STOPPED)
            jobs.record(peer, AgentMessage(role=MessageRole.TOOL, content="工具已完成", toolCallId="receipt"))
            jobs.record(peer, AgentMessage(role=MessageRole.ASSISTANT, content="已经核实"))
            jobs.signal(peer, WorkSignal.SUCCESS)
        }
        home(false).use { h ->
            val bridge = AndroidResident { h }
            val jobs = bridge.engine.jobs
            assertEquals(main.id, jobs.list(a.id, pendingOnly = true).single().id)
            assertEquals(supplement, bridge.mail.read(main.id).single().letter)
            assertTrue(jobs.received(main, first.id))
            assertFalse(jobs.received(main, supplement.message.id))
            assertTrue(runCatching { jobs.received(main.copy(owner = b.id), first.id) }.isFailure)
            assertTrue(runCatching { jobs.signal(main, WorkSignal.RESUME) }.isFailure)
            assertEquals(listOf("原封不动的委托\n第二行", "工具已完成", "已经核实"), jobs.read(peer).map { it.message.content })
            assertEquals("下一条", jobs.editor(main).text)
            assertEquals(listOf("share-A"), jobs.editor(main).receipts)
            val addition = text("换成青色")
            val renewed = jobs.follow(main, a, addition, fromEditor = true)
            assertTrue(jobs.editor(renewed).text.isEmpty())
            assertEquals(listOf(first, addition), jobs.read(renewed, context=true).map { it.message })
            assertTrue(runCatching { jobs.signal(main, WorkSignal.STOP) }.isFailure)
            assertTrue(runCatching { jobs.follow(main,a,addition) }.isFailure)
            jobs.signal(renewed, WorkSignal.SUCCESS)
            jobs.remove(renewed)
            assertTrue(bridge.mail.read(main.id).isEmpty())
            assertTrue(jobs.list(a.id, pendingOnly = true).isEmpty())
            assertEquals(peer.id, jobs.search(b.id, "原封").single().job)
            assertTrue(jobs.search(a.id,"蓝色").isEmpty())
            assertTrue(calls.isEmpty())
        }
    }

    private suspend fun PhoneHome.ask(who: String, question: String): JsonObject {
        val chat = target(who)
        val selection = command("models") { put("target", chat) }.jsonObject
        val run = command("send") {
            put("target", chat)
            put("request", java.util.UUID.randomUUID().toString())
            put("text", question)
            put("selection", selection.number("revision"))
            put("policy", selection.number("policy"))
            put("history", selection.number("history_epoch"))
        }.jsonObject.getValue("Admitted").jsonObject.number("run")
        fun status() = command("run") { put("target", chat); put("run", run) }.jsonObject
        return withTimeout(6_000) {
            var current = status()
            while (current.string("phase") in setOf("Accepted", "Requesting")) {
                delay(15)
                current = status()
            }
            assertEquals("Answered", current.string("phase"))
            current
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
        fun AssistantModels.editor() = ProvidersViewModel(this, GenerationState(), messages)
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
            val noChat = runCatching {
                h.command("choose_preset") {
                    put("scope", "default")
                    put("expected", 0)
                    put("service", first.id)
                    put("service_revision", 1)
                    put("model", shared.modelId)
                }
            }.exceptionOrNull()
            assertTrue(noChat is HomeFailure && noChat.code == "invalid")
            vm.selectPreset(savedFirst, shared, a, 0)
            b = models.create("小林")
            assertEquals(shared.id, vm.uiState(a).first().activePresetId)
            assertNull(vm.uiState(b).first().activePresetId)
            vm.selectPreset(savedFirst, shared, b, 0)
            val before = vm.uiState(a).first().selectionRevision
            h.command("choose_effort") {
                put("target", h.target(b))
                put("expected", h.selection(b).revision)
                put("effort", "xhigh")
            }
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
            assertEquals(second.id, receipt.string("service"))
            assertEquals(other.modelId, receipt.string("model"))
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
            assertEquals(first.id, h.ask(b, "仅回复这条私聊").string("service"))
            val outbound = calls.last()
            assertEquals("https://first.invalid/v1/chat/completions", outbound.url)
            // This generic provider supports up to high, not xhigh.
            assertEquals("high", Json.parseToJsonElement(outbound.body).jsonObject.string("reasoning_effort"))
            assertEquals(2, calls.size)
        }
        home(false).use { h ->
            val vm = h.models().editor()
            assertNull(vm.uiState(a).first().activePresetId)
            assertEquals(first.id, vm.uiState().first().profiles.single().id)
            assertEquals(shared.id, vm.uiState(b).first().activePresetId)
        }
    }
}
