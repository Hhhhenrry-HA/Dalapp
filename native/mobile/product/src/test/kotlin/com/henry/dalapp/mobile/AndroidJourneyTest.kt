package com.henry.dalapp.mobile

import android.app.Application
import android.os.Looper
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.descendants
import com.henry.dalapp.Dalapp
import com.henry.dalapp.R
import com.henry.dalapp.agent.*
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.speech.SpeechDelivery
import com.henry.dalapp.speech.SpeechException
import com.henry.dalapp.speech.VoiceBinding
import com.henry.dalapp.storage.*
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h915dp-xxhdpi", application = Application::class)
internal abstract class OriginalScreenJourney : ResidentFixture() {
    @org.junit.Before fun advanceFramesByDisplayTime() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    @org.junit.After fun releaseClock() {
        ShadowChoreographer.setPaused(false)
    }

    protected val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var content: ViewGroup

    protected fun SemanticsNode.tree(): Sequence<SemanticsNode> = sequence {
        yield(this@tree)
        for (child in children) yieldAll(child.tree())
    }

    protected fun roots() = (WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>() + content)
        .flatMap { it.descendants.filterIsInstance<ViewRootForTest>().toList() }.distinct()
    protected fun nodes() = roots().asSequence().flatMap {
        it.measureAndLayoutForTest()
        it.semanticsOwner.rootSemanticsNode.tree()
    }

    protected fun focusTopDialog() {
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() ?: return
        val decor = dialog.window?.decorView ?: return
        if (!dialog.isShowing || !decor.isAttachedToWindow || decor.hasWindowFocus()) return
        val root = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(decor, "getViewRootImpl")
        org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowViewRootImpl>(root)
            .callWindowFocusChanged(true)
    }

    protected fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < end) {
            main.idleFor(Duration.ofMillis(48))
            focusTopDialog()
            if (condition()) return
            runBlocking { delay(15) }
        }
        error(
            nodes().map { it.config }.joinToString { cfg ->
                listOfNotNull(
                    cfg.getOrNull(SemanticsProperties.ContentDescription),
                    cfg.getOrNull(SemanticsProperties.Text),
                    cfg.getOrNull(SemanticsActions.OnClick)?.label
                ).joinToString()
            }
        )
    }

    protected fun click(match: (SemanticsConfiguration) -> Boolean) {
        await {
            nodes().firstNotNullOfOrNull { node ->
                if (SemanticsProperties.Disabled !in node.config && match(node.config))
                    node.config.getOrNull(SemanticsActions.OnClick)?.action else null
            }?.invoke() == true
        }
    }

    protected fun button(label: String) = click { it.getOrNull(SemanticsProperties.Text)?.any { item -> item.text == label } == true }

    protected fun icon(label: String) = click { it.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
    protected fun has(label: String) = nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> label in t.text } == true }

    protected fun type(text: String) {
        await { nodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.SetText)?.action }?.invoke(AnnotatedString(text)) == true }
    }

    protected fun screen(resident: AndroidResident, link: JsonObject? = null, visit: ComponentActivity.() -> Unit) {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { controller ->
            main.idleFor(Duration.ofMillis(64))
            controller.windowFocusChanged(true)
            val activity = controller.get()
            content = activity.findViewById(android.R.id.content)
            activity.setContent { Dalapp(resident, link) }
            try {
                activity.visit()
            } finally {
                activity.setContent { }
                main.idleFor(Duration.ofMillis(160))
            }
        }
    }
}

// The Android dispatcher, frame clock and JNI class loader share the process.
// Give each journey a fresh host (forkEvery = 1); reopen the app inside it.
internal class AndroidJourneyTest : OriginalScreenJourney() {
    // The visible conversation must execute the selected model, keep the original
    // USER lines through a fold and restore the exact work without redispatch.
    // A violation loses work, duplicates a charge, or crosses private histories.
    @Test fun fromMessagesThroughWorkerAndBackAfterReopen() {
        val selected = ProviderModel(
            modelId = "actual-model",
            contextLength = 16384,
            maxOutputTokens = 1024,
            supportsReasoning = false
        )
        val writer = selected.copy(id = "summary", modelId = "summary-model", displayName = "资料整理", supportsTools = false)
        // Enough source material for a manual fold, without relying on the
        // tool catalog alone to exceed the post-fold input target.
        val first = "请查一下海口的天气，按工作计划逐条列出查询结果。" + "海口青云样本。".repeat(700)
        val answer = "海口今天晴，工作材料已经齐备。"
        val instruction = "后台核对记录，回报依据"
        val follow = "帮我核对材料"
        val continuation = "再补充日期"
        fun reply(text: String) = frame(buildJsonObject { put("content", text) }, "stop")
        respond = { upload ->
            val body = Json.parseToJsonElement(upload.body).jsonObject
            val last = body.getValue("messages").jsonArray.last().jsonObject
            when {
                body.string("model") == writer.modelId -> reply("海口晴")

                last.string("content") == first -> reply(answer)

                last.string("content") == follow -> tool(
                    "spawn_agent",
                    buildJsonObject {
                        put("title", "材料核对")
                        put("instruction", instruction)
                    }
                )

                last.string("content") == instruction -> reply("分身已核对原始材料")

                last.string("content") == continuation -> reply("周二的材料已核对")

                last["tool_call_id"]?.jsonPrimitive?.content == "call-spawn_agent" -> {
                    val receipt = Json.parseToJsonElement(last.string("content")).jsonObject
                    tool(
                        "wait_agent",
                        buildJsonObject {
                            put("id", receipt.string("id"))
                            put("run", receipt.string("run"))
                        }
                    )
                }

                last["tool_call_id"]?.jsonPrimitive?.content == "call-wait_agent" -> reply("主聊已收回核对结果")

                else -> error("Unexpected request")
            }
        }
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create("海风")
                models.saveProfile(
                    ProviderProfile(
                        name = "气象",
                        baseUrl = "https://model.invalid",
                        apiKey = "sample",
                        models = listOf(selected, writer)
                    )
                )
                resident.settings(resident.settings(), CompressionPreference(compactionPresetId = writer.id))
                assertNull(h.selection(id).record)
                id
            }
            screen(resident) {
                button("海风")
                icon(getString(R.string.context_measured_percent, 0))
                click { it.getOrNull(SemanticsActions.OnClick)?.label == getString(R.string.composer_switch_model) }
                button(selected.modelId)
                await { h.selection(id).record == selected.id }
                fun ask(text: String) {
                    type(text)
                    icon(getString(R.string.composer_send))
                }
                ask(first)
                await { has(answer) }
                ask(follow)
                await { has("主聊已收回核对结果") }
                assertTrue(calls.all { it.body.contains(selected.modelId) })
                val contextLabel = getString(R.string.context_usage_percent).substringBefore('%')
                click { config -> config.getOrNull(SemanticsProperties.ContentDescription)?.any {
                    it.startsWith(contextLabel) || it == getString(R.string.context_usage_unavailable)
                } == true }
                button(getString(R.string.context_compact))
                await { has(getString(R.string.context_confirm_title)) }
                await {
                    val label = getString(R.string.context_confirm_action)
                    val dialog = roots().map { it.semanticsOwner.rootSemanticsNode.tree() }.firstOrNull { tree ->
                        tree.any {
                            it.config.getOrNull(SemanticsProperties.Text)?.any { text ->
                                text.text == getString(R.string.context_confirm_title)
                            } == true
                        }
                    } ?: return@await false
                    val choices = dialog.mapNotNull { node ->
                        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true)
                            node.config.getOrNull(SemanticsActions.OnClick)?.action else null
                    }.toList()
                    choices.lastOrNull()?.invoke() == true
                }
                await { runBlocking { resident.chat.page(id).checkpoint?.string("text") == "海口晴" } }
            }
            id
        }
        val before = calls.size
        assertTrue(calls.last().body.contains(writer.modelId))
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button("海风")
                await { has("主聊已收回核对结果") }
                val page = runBlocking { resident.chat.page(who) }
                assertEquals(first, page.turns.last().lines.first().content)
                assertEquals(answer, page.turns.last().lines.last().content)
                assertEquals("海口晴", page.checkpoint?.string("text"))
                icon(getString(R.string.work_title))
                button("材料核对")
                await { has("分身已核对原始材料") }
                assertEquals(before, calls.size)
                type(continuation)
                icon(getString(R.string.composer_send))
                await { has("周二的材料已核对") }
            }
        }
        assertTrue(calls.last().body.contains(instruction))
        assertFalse(calls.last().body.contains(first))
        assertTrue(calls.last().body.contains(selected.modelId))
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button("海风")
                icon(getString(R.string.work_title))
                button("材料核对")
                await { has("周二的材料已核对") }
                assertEquals(before + 1, calls.size)
            }
            // The same names and model do not make the two histories
            // interchangeable. Opening an old hit must not submit a turn.
            screen(resident) {
                icon(getString(R.string.inbox_search_title))
                type("周二")
                button("周二的材料已核对")
                await { has(continuation) && has(getString(R.string.resident_bottom)) }
                assertFalse(has(first))
                icon(getString(R.string.work_back))
                await { nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "周二" } }
                type("海口今天")
                button(answer)
                await { has(first) && has(getString(R.string.resident_bottom)) }
                assertFalse(has(continuation))
                assertEquals(before + 1, calls.size)
            }
        }
    }
}

internal class HandoffJourneyTest : OriginalScreenJourney() {
    // One approved instruction must open the same journal on both sides.
    // Reopening or asking the worker for detail must not reissue the job
    // or expose the private conversation of either participant.
    @Test fun bothFriendsOpenTheWorkersJournal() {
        val sender = "小江"
        val worker = "小海"
        val question = "请同事一起核查，私聊备注不要传给他"
        val instruction = "核查北站时刻并列明出处"
        val answer = "北站六点，依据站内公告"
        val follow = "确认是早上吗"
        val detail = "是早上六点"
        val workerId = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                models.saveProfile(
                    ProviderProfile(
                        name = "出行", baseUrl = "https://rail.invalid", apiKey = "sample",
                        models = listOf("planner", "researcher").map { ProviderModel(modelId = it, supportsReasoning = false) }
                    )
                )
                val (a, b) = listOf(sender, worker).map { models.create(it) }
                for ((who, model) in listOf(a to "planner", b to "researcher")) {
                    models.choose(resident.chat.page(who).stamp, models.directory(who).first.single().toPresets().single { it.model == model })
                }
                b
            }
            respond = { upload ->
                val request = Json.parseToJsonElement(upload.body).jsonObject
                val last = request.getValue("messages").jsonArray.last().jsonObject
                when {
                    request.string("model") == "researcher" -> frame(buildJsonObject {
                        put("content", if (last.string("content") == follow) detail else answer)
                    }, "stop")
                    last.string("role") == "tool" -> frame(buildJsonObject { put("content", "已经交办") }, "stop")
                    else -> tool("delegate_task", buildJsonObject {
                        put("target", id)
                        put("instruction", instruction)
                    })
                }
            }
            screen(resident) {
                button(sender)
                type(question)
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(instruction) }
                assertEquals(1, calls.size)
                button(getString(R.string.resident_allow))
                await { has("已经交办") && has(answer) }
                button(getString(R.string.work_open))
                await { has(instruction) && has(answer) }
                assertFalse(has(question))
                type(follow)
                icon(getString(R.string.composer_send))
                await { has(detail) }
            }
            id
        }
        home(false).use { h ->
            val resident = AndroidResident { h }
            assertTrue(runBlocking { resident.chat.page(workerId).turns.isEmpty() })
            for (person in listOf(worker, sender)) screen(resident) {
                button(person)
                if (person == sender) {
                    await { has(answer) }
                    assertFalse(has(detail))
                }
                icon(getString(R.string.work_title))
                button(instruction)
                await { has(instruction) && has(answer) && has(follow) && has(detail) }
                assertFalse(has(question))
            }
        }
        val requests = calls.filter { Json.parseToJsonElement(it.body).jsonObject.string("model") == "researcher" }
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.body.contains(instruction) && !it.body.contains(question) })
        assertEquals(4, calls.size)
    }
}

internal class DeliveryJourneyTest : OriginalScreenJourney() {
    // Writing and sharing are distinct irreversible effects. An approval in
    // one window cannot authorize another, or be replayed after a restart.
    @Test fun writeThenReleaseOnlyAfterSeparateOwnerDecisions() {
        val body = "逐笔核对后的天气记录"
        val model = ProviderModel(modelId = "editor", supportsReasoning = false)
        val owner = home(true).use { h ->
            val resident = AndroidResident { h }
            val models = AssistantModels(resident, UiMessages())
            val id = runBlocking {
                val id = models.create("记录员")
                models.saveProfile(
                    ProviderProfile(
                        name = "写作",
                        baseUrl = "https://writer.invalid",
                        apiKey = "sample",
                        models = listOf(model)
                    )
                )
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            val project = h.command("project") {
                put("target", h.target(id))
                put("name", "天气")
            }.jsonObject.getValue("id")
            respond = { upload ->
                val last = Json.parseToJsonElement(upload.body).jsonObject.getValue("messages").jsonArray.last().jsonObject
                when (last["tool_call_id"]?.jsonPrimitive?.content) {
                    null -> tool(
                        "file_write",
                        buildJsonObject {
                            putJsonObject("destination") {
                                put("project", project)
                                put("path", "report.txt")
                            }
                            put("text", body)
                        }
                    )

                    "call-file_write" -> tool(
                        "release_reply",
                        buildJsonObject {
                            val version = Json.parseToJsonElement(last.string("content")).jsonObject.getValue("version")
                            putJsonArray("parts") {
                                addJsonObject { put("text", "记录如下") }
                                addJsonObject { put("file", version) }
                                addJsonObject { put("text", "核对结束") }
                            }
                        }
                    )

                    else -> frame(buildJsonObject { put("content", "已交付天气记录") }, "stop")
                }
            }
            screen(resident) {
                button("记录员")
                type("请写好后发给我")
                icon(getString(R.string.composer_send))
                button(getString(R.string.resident_review))
                await { has(body) }
                button(getString(R.string.resident_grant_write))
                await { !has(body) }
                button(getString(R.string.resident_review))
                await { has("记录如下") && has(body) && has("核对结束") }
                val ref = TurnRef(id, runBlocking { resident.chat.page(id).latest!! })
                assertTrue(runCatching { runBlocking { resident.released(ref) } }.exceptionOrNull() is HomeFailure)
                button(getString(R.string.resident_share))
                await { has("已交付天气记录") }
            }
            id
        }
        val sent = calls.size
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button("记录员")
                button(getString(R.string.resident_released))
                button(getString(R.string.resident_attached))
                await { has(body) }
            }
            val ref = TurnRef(owner, runBlocking { resident.chat.page(owner).latest!! })
            val receipt = runBlocking { resident.released(ref) }
            val version = receipt.getValue("parts").jsonArray[1].jsonObject.getValue("file").jsonObject
            // Both readers use the ordered public text exactly once. Wrong
            // recipients and revoked releases must never get speech input.
            val reading = VoiceBinding(resident)
            val source = SpeechDelivery(ref.run, receipt.getValue("audience"))
            fun parts(delivery: SpeechDelivery) = runBlocking {
                reading.segments("记录如下\n核对结束", null, owner, delivery)
            }
            assertEquals(listOf("记录如下\n核对结束"), parts(source))
            val other = source.copy(audience = buildJsonObject { put("group", 1L) })
            assertTrue(runCatching { parts(other) }.exceptionOrNull() is SpeechException)
            h.command("withdraw") {
                put("target", h.target(owner))
                put("run", ref.run)
            }
            assertTrue(runCatching { runBlocking { resident.fileBytes(ref, version, receipt, 1) } }.exceptionOrNull() is HomeFailure)
            assertTrue(runCatching { parts(source) }.exceptionOrNull() is SpeechException)
            assertEquals(body, runBlocking { resident.fileBytes(ref, version, null, 0) }.decodeToString())
            assertEquals(sent, calls.size)
        }
    }
}

internal class StreamJourneyTest : OriginalScreenJourney() {
    // A paid response can end between two chunks. Stop must preserve what was
    // shown and the original document. Reopening may not send either again.
    @Test fun stopMidStreamAndRecordTheOriginalReceiptAfterReopen() {
        val partial = "第一段已经到达"
        val question = "核对附件里的数"
        val text = "气温 23℃"
        val raw = text.encodeToByteArray()
        val file = MessageAttachment(
            name = "气温.txt",
            mimeType = "text/plain",
            kind = AttachmentKind.TEXT_DOCUMENT,
            sizeBytes = raw.size.toLong(),
            sha256 = java.security.MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) }
        )
        val pipe = okio.Pipe(8192)
        val who = home(true).use { h ->
            val resident = AndroidResident { h }
            val id = runBlocking {
                val models = AssistantModels(resident, UiMessages())
                val id = models.create("气象员")
                val model = ProviderModel(modelId = "stream", supportsReasoning = false)
                models.saveProfile(
                    ProviderProfile(
                        name = "天气",
                        baseUrl = "https://weather.invalid",
                        apiKey = "sample",
                        models = listOf(model)
                    )
                )
                models.choose(resident.chat.page(id).stamp, models.directory(id).first.single().toPresets().single())
                id
            }
            h.incoming(file.id).writeBytes(raw)
            h.command("draft") {
                put("address", id)
                putJsonObject("edit") {
                    put("text", question)
                    put("files", ResidentJson.encodeToJsonElement(listOf(file)))
                }
            }
            bodyStream = pipe
            screen(resident) {
                try {
                    button("气象员")
                    icon(getString(R.string.composer_send))
                    await { calls.isNotEmpty() && has(question) }
                    assertTrue(calls.single().body.contains(text))
                    val bytes = okio.Buffer().writeUtf8("""data: {"id":"partial","choices":[{"index":0,"delta":{"content":"$partial"},"finish_reason":null}]}""" + "\n\n")
                    pipe.sink.write(bytes, bytes.size)
                    await { has(partial) }
                    icon(getString(com.henry.dalapp.designsystem.R.string.status_stop_replying))
                    await { runBlocking { resident.chat.page(id).turns.first().phase == "Stopping" } }
                } finally {
                    pipe.sink.close()
                }
                await { has(getString(R.string.resident_check_receipt)) }
                assertEquals(JsonNull, h.command("draft") { put("address", id) })
                assertFalse(h.incoming(file.id).exists())
            }
            id
        }
        bodyStream = null
        home(false).use { h ->
            val resident = AndroidResident { h }
            screen(resident) {
                button("气象员")
                await { has(question) && has(partial) }
                button(getString(R.string.resident_check_receipt))
                await { has(getString(R.string.resident_model_receipt)) }
                await { nodes().mapNotNull { it.config.getOrNull(SemanticsActions.SetText)?.action }.lastOrNull()?.invoke(AnnotatedString("已确认原账单")) == true }
                button(getString(R.string.resident_record_receipt))
                await { has(getString(R.string.work_interrupted)) }
            }
        }
        home(false).use { h ->
            val chat = AndroidResident { h }.chat
            val turn = runBlocking { chat.page(who).turns.single() }
            assertEquals("Interrupted", turn.phase)
            assertEquals(question, turn.lines.first().content)
            assertEquals(partial, turn.lines.last().content)
            assertEquals(file, turn.lines.first().attachments.single())
            val original = h.command("attachment") {
                put("target", h.target(who))
                put("id", file.id)
                put("offset", 0)
            }.jsonArray.map { it.jsonPrimitive.int.toByte() }.toByteArray()
            assertArrayEquals(raw, original)
            runBlocking { chat.forget(who, turn.root!!) }
            assertThrows(HomeFailure::class.java) {
                h.command("attachment") {
                    put("target", h.target(who))
                    put("id", file.id)
                    put("offset", 0)
                }
            }
            assertEquals(1, calls.size)
        }
    }
}
