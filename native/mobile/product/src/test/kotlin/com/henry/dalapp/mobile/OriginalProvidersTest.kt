package com.henry.dalapp.mobile

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import com.henry.dalapp.ui.navigation.Route
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import androidx.core.view.descendants
import com.henry.dalapp.LocalChatEntry
import com.henry.dalapp.TaskNotifications
import com.henry.dalapp.agent.*
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.ComposerCaptureHost
import com.henry.dalapp.feature.chat.R as ChatR
import com.henry.dalapp.feature.providers.*
import com.henry.dalapp.feature.providers.R
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.media.SpeechOutput
import com.henry.dalapp.session.*
import com.henry.dalapp.speech.SpeechEngine
import com.henry.dalapp.speech.SpeechStore
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.storage.HostFleet
import com.henry.dalapp.storage.HostedDraft
import com.henry.dalapp.storage.HostedDraftStore
import com.henry.dalapp.storage.Letter
import com.henry.dalapp.storage.MailEvent
import com.henry.dalapp.tasks.AndroidTasks
import com.henry.dalapp.ui.theme.DalappTheme
import java.io.File
import java.security.SecureRandom
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class PreviewApplication : Application()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "zh-rCN-w411dp-h915dp-xxhdpi", application = PreviewApplication::class)
class OriginalProvidersTest {
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var content: ViewGroup

    private fun SemanticsNode.tree(): Sequence<SemanticsNode> = sequence {
        yield(this@tree)
        for (child in children) yieldAll(child.tree())
    }

    private fun roots() = (WindowInspector.getGlobalWindowViews().filterIsInstance<ViewGroup>() + content)
        .flatMap { it.descendants.filterIsInstance<ViewRootForTest>().toList() }.distinct()
    private fun nodes() = roots().asSequence().flatMap {
        it.measureAndLayoutForTest()
        it.semanticsOwner.rootSemanticsNode.tree()
    }

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < end) {
            main.idleFor(Duration.ofMillis(48))
            if (condition()) return
            runBlocking { delay(15) }
        }
        error(nodes().map { it.config }.joinToString { cfg ->
            listOfNotNull(cfg.getOrNull(SemanticsProperties.ContentDescription), cfg.getOrNull(SemanticsProperties.Text),
                cfg.getOrNull(SemanticsActions.OnClick)?.label).joinToString()
        })
    }

    private fun click(match: (SemanticsConfiguration) -> Boolean) {
        await {
            nodes().firstNotNullOfOrNull { node ->
                if (match(node.config)) node.config.getOrNull(SemanticsActions.OnClick)?.action else null
            }?.invoke() == true
        }
    }

    private fun button(label: String) = click { it.getOrNull(SemanticsProperties.Text)?.any { item -> item.text == label } == true }

    private fun render(name: String, sheet: Boolean = false) {
        main.idleFor(Duration.ofMillis(480))
        val original = content.descendants.filterIsInstance<ViewRootForTest>().first()
        val root = if (sheet) roots().first { it != original } else original
        root.measureAndLayoutForTest()
        val view = root.view
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        if (sheet) original.view.draw(canvas)
        view.draw(canvas)
        val output = File(checkNotNull(System.getProperty("productPreview"))).apply { mkdirs() }
        output.resolve("$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    // Keep the full chat and compactor, replacing only system foreground
    // promotion and the two model transports. No endpoint is contacted.
    private object Foreground : GenerationHost {
        var refuseOnce = false
        override suspend fun <T> run(progress: GenerationProgress, requestStop: (() -> Unit)?, block: suspend () -> T): T {
            if (refuseOnce) {
                refuseOnce = false
                throw GenerationUnavailable(IllegalStateException())
            }
            return block()
        }
        override fun update(progress: GenerationProgress) = Unit
    }

    private class Samples(private val summary: Boolean) : LlmAdapter {
        var work: (suspend (LlmChatRequest, (StreamDraft) -> Unit) -> LlmChatResult)? = null
        val replies = mutableListOf<String>()
        var finish = CompletableDeferred<Unit>()
        @Volatile var returned = 0L

        override suspend fun fetchModels(preset: ModelPreset): List<String> = error("Unexpected discovery")

        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
            work?.let { return it(request, onDraft) }
            val index = replies.size + 1
            val answer = if (summary) "归档至第 $index 项" else "这份周报已经整理好，编号 $index。"
            replies.add(answer)
            if (!summary) {
                onDraft(StreamDraft("这份周报"))
                finish.await()
                onDraft(StreamDraft(answer))
            }
            val calls = if (summary && request.preset.supportsTools)
                listOf(ToolCall("fold-$index", request.tools.last().name, """{"content":"$answer"}""")) else emptyList()
            val result = LlmChatResult(if (calls.isEmpty()) answer else "", toolCalls = calls, finishReason = "stop",
                requestLog = RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "", statusCode = 200))
            returned = System.nanoTime()
            return result
        }
    }

    // A crash before the host acknowledges an upload must not cost either the file or the next draft.
    @Test fun offlineFilesStayWithTheirOwnBubble() = runBlocking {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val key = com.henry.dalapp.host.HostedId(java.util.UUID.randomUUID().toString(), java.util.UUID.randomUUID().toString())
        val original = app.noBackupFilesDir.resolve("hosted-drafts/${key.server}/${key.assistant}/files/first.txt")
        original.parentFile!!.mkdirs()
        original.writeText("工作原件")
        val note = MessageAttachment(name = "稿件.txt", mimeType = "text/plain", localPath = original.path, sizeBytes = original.length())
        val draft = HostedDraft(text = "帮我核对原稿", files = listOf(note))
        val slots = ProfileSlots({ null }, { _, _ -> error("unexpected write") }, {}, {})
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        fun open(new: Boolean) = PhoneHome(app.cacheDir.resolve("offline"), secret.copyOf(), new, slots, { null }, null)
        val next = HostedDraft(text = "这是下一条")
        open(true).use { home ->
            val mail = AndroidResident { home }.mail
            val store = HostedDraftStore(app, key)
            store.save(draft)
            val msg = AgentMessage(role = MessageRole.USER, content = draft.text, attachments = draft.files)
            val saved = mail.save(key.key, Letter(msg, "review", 3, ApprovalMode.ASK))
            store.detach(draft)
            val ready = mail.move(saved, MailEvent.DETACHED)
            store.save(next)
            mail.move(ready, MailEvent.DISPATCH)
        }
        open(false).use { home ->
            val mail = AndroidResident { home }.mail
            val store = HostedDraftStore(app, key)
            val checking = mail.read(key.key).single()
            val files = checking.letter.message.attachments
            assertEquals(next, store.load(files))
            assertEquals("工作原件", File(files.single().localPath).readText())
            mail.remove(mail.move(checking, MailEvent.ACCEPTED))
            store.release(files)
            assertFalse(original.exists())
            assertEquals(next, store.load(emptyList()))
        }
    }

    // The ring and service editor must agree, or the next send can be misrouted.
    @Test fun ringAndEditorChangeOnlyTheChosenAssistant() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().windowFocusChanged(true).use { controller ->
            val activity = controller.get()
            val app = activity.application
            content = activity.findViewById(android.R.id.content)
            val base = activity.cacheDir.resolve("preview").apply { check(mkdir()) }
            val payloads = mutableMapOf<String, ByteArray>()
            val slots = ProfileSlots(
                { payloads[it.decodeToString()] }, { k, v -> payloads[k.decodeToString()] = v },
                { payloads.remove(it.decodeToString()) }, { error("unexpected deletion") },
            )
            val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
            PhoneHome(base.resolve("home"), secret, true, slots, { null }, null).use { home ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val speech = SpeechStore(app)
                val engine = SpeechEngine(app, speech)
                try {
                    val messages = UiMessages()
                    val bridge = AndroidResident { home }
                    val models = AssistantModels(bridge, messages)
                    val repo = DalappRepository.create(app, models, bridge.engine, base.resolve("people"), base.resolve("skills"), base.resolve("files"))
                    val generation = GenerationState()
                    val vm = ProvidersViewModel(models, generation, messages)
                    val model = ProviderModel(modelId = "text-pro", displayName = "长文写作")
                    val first = ProviderModel(modelId = "text-fast", displayName = "日常对话", supportsVision = false)
                    val service = ProviderProfile(name = "日常助手", baseUrl = "https://preview.invalid", models = listOf(first, model))
                    val who = runBlocking {
                        repo.openStorage()
                        vm.saveProfile(service)
                        repo.ensureAssistant()
                    }
                    val skills = SkillCatalog(repo)
                    val inactive = CoroutineScope(SupervisorJob()).also { it.cancel() }
                    val fleet = HostFleet(app, repo, inactive, skills, flowOf(null))
                    val notices = TaskNotifications(app)
                    val llm = DirectLlmClient(OkHttpClient.Builder().addInterceptor { error("Unexpected model request") }.build())
                    val chatModel = Samples(false)
                    val compressor = Samples(true)
                    val chat = LocalChat(
                        app, fleet, repo, llm, AgentRunner(chatModel), ContextCompactor(compressor), WebToolsClient(),
                        ImageGenClient(repo.attachmentStore.root), AttachmentImporter(app.contentResolver, repo.attachmentStore),
                        SpeechOutput(app), speech, engine, notices,
                        AndroidTasks(app, repo.taskStore, generation, scope, notices, messages),
                        GallerySaver(app.contentResolver, repo.attachmentStore), ChatSession(repo, generation, scope),
                        ExecutionEnvironments(repo, scope, fleet), skills, McpToolbox(repo, McpHttpClient(), scope), messages,
                        generation, SettingsState(repo, scope), scope, Foreground,
                    )

                    val editor = mutableStateOf<Route.Presets?>(Route.Presets())
                    activity.setContent {
                        DalappTheme(dynamicColor = false) {
                            ComposerCaptureHost(chat) { _, _ ->
                                val page = editor.value
                                if (page == null) {
                                    LocalChatEntry(chat, chat.uiState.collectAsState().value,
                                        { editor.value = it as Route.Presets }, {}, {}, {})
                                } else {
                                    val owner = page.ownerId
                                    val state = remember(owner) { vm.uiState(owner) }.collectAsState(ProvidersUiState()).value
                                    PresetsScreen(state.profiles, state.activePresetId, { editor.value = null },
                                        owner?.let { id ->
                                            { profile, record ->
                                                vm.selectPreset(profile, record, id, state.selectionRevision)
                                                editor.value = null
                                            }
                                        },
                                        vm::saveProfile, vm::deleteProfile, vm::fetchModels, fleet, owner)
                                }
                            }
                        }
                    }
                    button(first.displayName)
                    render("manage")
                    await { chat.uiState.value.currentConversation?.id == who && chat.uiState.value.providerProfiles.isNotEmpty() }
                    assertNull(chat.uiState.value.activePreset)
                    editor.value = null
                    val noUsage = app.getString(ChatR.string.context_usage_unavailable)
                    val empty = app.getString(ChatR.string.context_measured_percent, 0)
                    fun ring() = click {
                        it.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text == empty || text == noUsage } == true
                    }
                    render("chat")
                    ring()
                    click { it.getOrNull(SemanticsActions.OnClick)?.label == app.getString(ChatR.string.composer_switch_model) }
                    render("picker", sheet = true)
                    button(first.displayName)
                    await { chat.uiState.value.activePreset?.id == first.id }
                    ring()
                    await {
                        nodes().firstNotNullOfOrNull { it.config.getOrNull(SemanticsActions.SetProgress)?.action }
                            ?.invoke(ReasoningLevel.HIGH.ordinal.toFloat()) == true
                    }
                    await { chat.uiState.value.activeReasoningLevel == ReasoningLevel.HIGH }
                    render("ring", sheet = true)
                    val second = runBlocking { chat.createAssistant("小林") }
                    assertNull(runBlocking { repo.getConversation(second) }?.presetId)
                    val draft = chat.uiState.value.media.draft
                    draft.text = "明早提醒我交周报"
                    click { it.getOrNull(SemanticsActions.OnClick)?.label == app.getString(ChatR.string.composer_switch_model) }
                    click { it.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(ChatR.string.context_manage_models)) == true }
                    assertEquals(who, editor.value?.ownerId)
                    await { nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == first.displayName } == true } }
                    render("models")
                    button(activity.getString(R.string.providers_manage_service))
                    render("service")
                    button(activity.getString(R.string.providers_use_model))
                    await { chat.uiState.value.activePreset?.id == model.id }
                    assertEquals(ReasoningLevel.AUTO, chat.uiState.value.activeReasoningLevel)
                    assertEquals("明早提醒我交周报", chat.uiState.value.media.draft.text)
                    assertNull(runBlocking { vm.uiState().first() }.activePresetId)
                    chat.selectConversation(second)
                    await { chat.uiState.value.currentConversation?.id == second }
                    assertNull(chat.uiState.value.activePreset)
                    chat.selectConversation(who)
                    await { chat.uiState.value.currentConversation?.id == who }
                    assertEquals(model.id, chat.uiState.value.activePreset?.id)
                    assertEquals("明早提醒我交周报", chat.uiState.value.media.draft.text)
                    render("returned")
                    // Changing the connection while keeping the record ID must
                    // not allow a stale draft to cross the admission boundary.
                    runBlocking {
                        val stale = checkNotNull(repo.getConversation(who))
                        val profile = vm.uiState(who).first().profiles.single()
                        vm.saveProfile(profile.copy(baseUrl = "https://updated.invalid"))
                        val question = AgentMessage(role = MessageRole.USER, content = draft.text)
                        val rejected = runCatching { repo.saveQuestion(stale, question, model.id) }.exceptionOrNull()
                        assertTrue(rejected is DalappRepository.SelectionChanged)
                        assertTrue(repo.getMessages(who).isEmpty())
                        assertEquals(draft.text, repo.loadDrafts().single { it.owner == who }.text)
                    }
                    assertEquals(JsonNull, home.command("latest_private") { put("target", home.target(who)) })

                    // A saved reply must replace the streaming row exactly once and release
                    // the next turn. Applied summaries must leave the original searchable.
                    // A synchronous vsync would spin the presence light forever inside idleFor().
                    org.robolectric.shadows.ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
                    org.robolectric.shadows.ShadowChoreographer.setPaused(true)
                    val needle = "商定蓝色样稿"
                    val older = listOf(AgentMessage(role = MessageRole.USER, content = needle),
                        AgentMessage(role = MessageRole.ASSISTANT, content = "方案的三个细节。".repeat(140)))
                    runBlocking { repo.appendPrelude(who, older) }
                    await { chat.uiState.value.messages.lastOrNull()?.id == older.last().id &&
                        chat.uiState.value.currentConversation == runBlocking { repo.getConversation(who) } }
                    repeat(3) { index ->
                        val input = chat.uiState.value.media.draft
                        input.text = "整理周报第 $index 部分，" + "实地记录，请保留。".repeat(20)
                        chatModel.finish = CompletableDeferred()
                        Foreground.refuseOnce = index == 0
                        chat.sendMessage(input)
                        if (index == 0) {
                            // Background service denied before the run: one visible retry, zero phantom requests.
                            await { !generation.isBusy(who) && !input.saving }
                            val unsent = runBlocking { bridge.mail.read(who) }.single()
                            assertEquals(com.henry.dalapp.storage.Delivery.FAILED, unsent.state)
                            assertTrue(chatModel.replies.isEmpty())
                            assertTrue(input.text.isEmpty())
                            click { it.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(ChatR.string.mail_failed)) == true }
                            button(app.getString(ChatR.string.mail_retry))
                        }
                        await { chat.uiState.value.isGenerating && chat.uiState.value.streamingMessage?.content == "这份周报" }
                        assertTrue(input.text.isEmpty())
                        val following = "等会再发的草稿-$index"
                        input.text = following
                        chatModel.finish.complete(Unit)
                        await { !generation.isBusy(who) && chat.uiState.value.runId == null && !chat.uiState.value.isGenerating &&
                            chat.uiState.value.streamingMessage == null && chat.uiState.value.messages.lastOrNull()?.content == chatModel.replies.last() }
                        assertEquals(following, chat.uiState.value.media.draft.text)
                        assertTrue(runBlocking { bridge.mail.read(who) }.isEmpty())
                        val reply = chat.uiState.value.messages.last()
                        assertEquals(index + 1, chatModel.replies.size)
                        assertEquals(1, chat.uiState.value.messages.count { it.id == reply.id })
                        val answerMs = (System.nanoTime() - chatModel.returned) / 1_000_000
                        chat.compactCurrentConversation(chat.uiState.value)
                        await { !generation.isBusy(who) && chat.uiState.value.runId == null &&
                            !chat.uiState.value.isCompacting && chat.uiState.value.messages.lastOrNull()?.compaction?.applied == true }
                        val summaryMs = (System.nanoTime() - compressor.returned) / 1_000_000
                        println("CHAT turn=$index afterReplyMs=$answerMs afterLastSummaryMs=$summaryMs summaryCalls=${compressor.replies.size}")
                        val rows = chat.uiState.value.messages
                        assertTrue(HistoryProjector.activeSlice(rows).any { it.id == reply.id })
                        assertFalse(HistoryProjector.activeSlice(rows).any { it.id == older.first().id })
                        assertEquals(older.first().id, runBlocking { repo.searchMessages(needle, who) }.single().messageId)
                    }
                    repeat(12) { main.idleFor(Duration.ofMillis(16)) }
                    render("conversation")
                    // One real multi-call response starts two identical-looking workers. Neither can
                    // read the main private transcript. The user can visit and stop only the second.
                    val desk = bridge.engine.jobs
                    val releaseA = CompletableDeferred<Unit>()
                    val firstStarted = CompletableDeferred<Unit>()
                    val secondStarted = CompletableDeferred<Unit>()
                    val summaryStarted = CompletableDeferred<Unit>()
                    val gathered = CompletableDeferred<Unit>()
                    val isolated = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
                    val requestCount = java.util.concurrent.atomic.AtomicInteger(0)
                    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                    chatModel.work = { req, stream ->
                        fun reply(value: String, vararg tools: ToolCall) = LlmChatResult(value,
                            toolCalls = tools.toList(), finishReason = "stop",
                            requestLog = RequestLogEntry(provider = req.preset.provider, model = req.preset.model, url = "", statusCode = 200))
                        val lines = req.messages.filter { it.role == MessageRole.USER }.map { it.content }
                        if (req.conversationId == who) {
                            when (requestCount.incrementAndGet()) {
                                1 -> {
                                    check(req.tools.any { it.name == "spawn_agent" })
                                    reply("", ToolCall("split-A","spawn_agent","""{"title":"核对引文","instruction":"逐字核对附件中的原始引文。"}"""),
                                        ToolCall("split-B","spawn_agent","""{"title":"核对日期","instruction":"仅核对日期，列出疑点。"}"""))
                                }
                                2 -> {
                                    check(req.messages.count { it.toolName == "spawn_agent" && it.toolStatus == ToolOutcomeStatus.SUCCEEDED } == 2)
                                    summaryStarted.complete(Unit)
                                    gathered.await()
                                    val id = desk.list(who).single { it.title == "核对引文" }.id
                                    reply("",ToolCall("collect","agent_status","""{"id":"$id"}"""))
                                }
                                else -> {
                                    check(req.messages.last { it.toolName == "agent_status" }.content.contains("引文已核对"))
                                    finished.set(true)
                                    reply("已汇总核对结果。")
                                }
                            }
                        } else {
                            isolated.add(lines)
                            if (lines.first().contains("引文")) {
                                stream(StreamDraft("正在核对原始引文。"))
                                firstStarted.complete(Unit)
                                releaseA.await()
                                reply(if (lines.size == 1) "引文已核对。" else "后续核对已完成。")
                            } else {
                                stream(StreamDraft(if (lines.size > 1) "已有补充，继续核对。" else "正在核对日期。"))
                                secondStarted.complete(Unit)
                                awaitCancellation()
                            }
                        }
                    }
                    val ask = chat.uiState.value.media.draft
                    ask.text = "分别核对引文和日期，做好后汇总。"
                    chat.sendMessage(ask)
                    try {
                        await { firstStarted.isCompleted && secondStarted.isCompleted && summaryStarted.isCompleted }
                    } catch (failure: IllegalStateException) {
                        val snap = runBlocking { desk.list(who).associate { job ->
                            job.title to (job.state to desk.read(job).map { line -> line.message.content.take(110) })
                        } }
                        error("workers=$snap private=${chat.uiState.value.messages.takeLast(4).map { it.content.take(150) }} " +
                            "requests=${requestCount.get()} inputs=$isolated")
                    }
                    val threads = runBlocking { desk.list(who) }
                    val checkA = threads.single { it.title == "核对引文" }
                    val checkB = threads.single { it.title == "核对日期" }
                    assertTrue(threads.all { it.active })
                    assertEquals(2, isolated.size)
                    assertTrue(isolated.all { it.size == 1 && needle !in it.single() })
                    val waitingText = "主聊的下一条"
                    ask.text = waitingText
                    fun icon(resource: Int) = click { it.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(resource)) == true }
                    icon(ChatR.string.work_title)
                    await { roots().size > 1 }
                    repeat(20) { main.idleFor(Duration.ofMillis(16)) }
                    render("worklist", sheet = true)
                    button(checkB.title)
                    await { roots().size == 1 && nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { line ->
                        line.text.contains("仅核对日期") } == true } }
                    render("worker")
                    val note = "把日期统一为北京时间"
                    await { nodes().firstNotNullOfOrNull { node ->
                        node.config.getOrNull(SemanticsActions.SetText)?.action
                    }?.invoke(androidx.compose.ui.text.AnnotatedString(note)) == true }
                    icon(ChatR.string.input_steer)
                    await { isolated.size == 3 && isolated.last().last() == note }
                    assertEquals(listOf("仅核对日期，列出疑点。",note), isolated.last())
                    assertTrue(runBlocking { desk.read(checkA) }.none { it.message.content == note })
                    assertTrue(chat.uiState.value.messages.none { it.content == note })
                    icon(com.henry.dalapp.designsystem.R.string.status_stop_replying)
                    await { runBlocking { desk.list(who) }.single { it.id == checkB.id }.state == "stopped" }
                    assertTrue(chat.uiState.value.isGenerating)
                    assertTrue(runBlocking { desk.list(who) }.single { it.id == checkA.id }.active)
                    icon(ChatR.string.work_back)
                    releaseA.complete(Unit)
                    await { runBlocking { desk.list(who) }.single { it.id == checkA.id }.state == "done" }
                    gathered.complete(Unit)
                    await { !generation.isBusy(who) && finished.get() && !chat.uiState.value.isGenerating }
                    assertEquals(waitingText, chat.uiState.value.media.draft.text)
                    assertEquals("引文已核对。", runBlocking { desk.read(checkA) }.last().message.content)
                    assertTrue(chat.uiState.value.messages.none { it.role == MessageRole.USER && it.content.contains("仅核对日期") })
                    // The A -> B commission starts only after its approval. Both entries must
                    // open the same task; neither user's ordinary messages travel with it.
                    val peerService = runBlocking { vm.uiState().first().profiles.single() }
                    runBlocking { vm.selectPreset(peerService, peerService.models.first(), second, 0) }
                    val instruction = "只核对原文里的日期，保留所有出处。"
                    val peerCalls = java.util.concurrent.atomic.AtomicInteger()
                    val issued = java.util.concurrent.atomic.AtomicBoolean(false)
                    chatModel.work = { req, _ ->
                        val calls = if (req.conversationId == who && issued.compareAndSet(false, true))
                            listOf(ToolCall("delegate-1", DELEGATE_TASK_TOOL,
                                """{"targetId":"$second","title":"检查日期来源","task":"$instruction"}""")) else emptyList()
                        if (req.conversationId != who) {
                            val incoming = req.messages.filter { it.role == MessageRole.USER }
                            check(incoming.first().content == instruction && incoming.first().delegationSource?.assistantId == who)
                            check(incoming.none { it.content.contains(needle) })
                            check(req.tools.none { it.name in setOf("spawn_agent","search_work", DELEGATE_TASK_TOOL) })
                            peerCalls.incrementAndGet()
                        }
                        LlmChatResult(if (calls.isNotEmpty()) "" else if (req.conversationId == who) "已交给小林。" else "日期与出处相符。",
                            toolCalls = calls, finishReason = "stop",
                            requestLog = RequestLogEntry(provider = req.preset.provider, model = req.preset.model, url = "", statusCode = 200))
                    }
                    ask.text = "请小林独立核对这份资料。"
                    chat.sendMessage(ask)
                    await { chat.uiState.value.pendingApproval != null }
                    val pendingApproval = checkNotNull(chat.uiState.value.pendingApproval)
                    assertTrue(runBlocking { desk.list(second) }.isEmpty())
                    val duringApproval = "补充说明：核对完成告诉我"
                    ask.text = duringApproval
                    icon(ChatR.string.input_steer)
                    await { ask.text.isEmpty() }
                    assertSame(pendingApproval, chat.uiState.value.pendingApproval)
                    assertTrue(runBlocking { desk.list(second) }.isEmpty())
                    chat.resolveApproval(second, pendingApproval, true)
                    assertSame(pendingApproval, chat.uiState.value.pendingApproval)
                    chat.resolveApproval(who, pendingApproval, true)
                    await { peerCalls.get() == 1 && !generation.isBusy(who) &&
                        chat.uiState.value.delegations.values.any { it.status == com.henry.dalapp.storage.DelegationStatus.SUCCEEDED } }
                    val receipt = runBlocking { desk.list(second).single() }
                    val trace = runBlocking { repo.getMessages(who) }
                    assertEquals(1, trace.count { it.content == duringApproval })
                    assertEquals(1, trace.count { it.toolCallId == "delegate-1" })
                    assertTrue(trace.indexOfFirst { it.content == duringApproval } > trace.indexOfFirst { it.toolCallId == "delegate-1" })
                    assertEquals(receipt.id, runBlocking { desk.list(who) }.single { it.handoff != null }.id)
                    assertEquals(instruction, runBlocking { desk.read(receipt) }.first().message.content)
                    button(app.getString(ChatR.string.work_open))
                    await { nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { node -> node.text.contains(instruction) } == true } }
                    render("commission")
                    icon(ChatR.string.work_back)
                    chat.selectConversation(second)
                    await { chat.uiState.value.currentConversation?.id == second }
                    assertTrue(chat.uiState.value.messages.none { it.content.contains(instruction) })
                    icon(ChatR.string.work_title)
                    button(receipt.title)
                    await { nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { node -> node.text.contains("日期与出处相符") } == true } }
                    assertEquals(1, peerCalls.get())
                    icon(ChatR.string.work_back)
                    chat.selectConversation(who)
                    await { chat.uiState.value.currentConversation?.id == who }
                    // During a live answer, preserve the visible fragment but do not replay the
                    // request. Long-press leaves this answer alone and begins the next user turn.
                    val inputs = java.util.concurrent.CopyOnWriteArrayList<List<String>>()
                    val exitStream = CompletableDeferred<Unit>()
                    val letAnswerEnd = CompletableDeferred<Unit>()
                    val firstText = "先按月份整理"
                    val steering = "补充：只整理四月"
                    val later = "下一轮再单列假日"
                    val fragment = "我先按全年分组。"
                    chatModel.work = { request, stream ->
                        val lines = request.messages.map { it.content }
                        inputs.add(lines)
                        when (inputs.size) {
                            1 -> try {
                                stream(StreamDraft(fragment))
                                awaitCancellation()
                            } finally { exitStream.complete(Unit) }
                            2 -> {
                                stream(StreamDraft("现在按四月"))
                                letAnswerEnd.await()
                                LlmChatResult("已按四月整理。", finishReason = "stop", requestLog =
                                    RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "", statusCode = 200))
                            }
                            else -> LlmChatResult("已单列假日。", finishReason = "stop", requestLog =
                                RequestLogEntry(provider = request.preset.provider, model = request.preset.model, url = "", statusCode = 200))
                        }
                    }
                    val activeDraft = chat.uiState.value.media.draft
                    activeDraft.text = firstText
                    chat.sendMessage(activeDraft)
                    await { chat.uiState.value.acceptsInput && chat.uiState.value.streamingMessage?.content == fragment }
                    activeDraft.text = steering
                    render("steer")
                    icon(ChatR.string.input_steer)
                    await { exitStream.isCompleted && inputs.size == 2 && chat.uiState.value.streamingMessage?.content == "现在按四月" }
                    assertEquals(listOf(firstText, fragment, steering), inputs[1].filter { it in setOf(firstText,fragment,steering) })
                    activeDraft.text = later
                    await { nodes().firstNotNullOfOrNull { node ->
                        if (node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(app.getString(ChatR.string.input_steer)) == true)
                            node.config.getOrNull(SemanticsActions.OnLongClick)?.action else null
                    }?.invoke() == true }
                    await { activeDraft.text.isEmpty() }
                    assertEquals(2, inputs.size)
                    render("queue")
                    activeDraft.text = "把草稿留在这里"
                    letAnswerEnd.complete(Unit)
                    await { !generation.isBusy(who) && chat.uiState.value.messages.lastOrNull()?.content == "已单列假日。" }
                    assertEquals(3, inputs.size)
                    assertEquals(listOf("已按四月整理。",later), inputs.last().filter { it == later || it == "已按四月整理。" })
                    val savedRows = runBlocking { repo.getMessages(who) }
                    for (line in listOf(firstText, fragment, steering, later)) assertEquals(1, savedRows.count { it.content == line })
                    assertEquals("把草稿留在这里", activeDraft.text)
                    assertTrue(runBlocking { bridge.mail.read(who) }.isEmpty())

                    // A pending work supplement protects its own file until the work is removed.
                    runBlocking {
                        val file = File(repo.attachmentStore.root, "supplement.txt")
                        file.parentFile!!.mkdirs()
                        file.writeText("仍要交给分身的原稿")
                        val note = MessageAttachment(name = file.name, mimeType = "text/plain", localPath = file.path)
                        val input = AgentMessage(role = MessageRole.USER, content = "核对", attachments = listOf(note))
                        val sent = bridge.mail.save(checkB.id, Letter(
                            input, model.id, checkB.binding, ApprovalMode.ASK, during = checkB.run))
                        bridge.mail.move(sent, MailEvent.DETACHED)
                        repo.discardUnreferencedDraftFile(note)
                        assertEquals("仍要交给分身的原稿", file.readText())
                        repo.dropWork(checkB)
                        assertFalse(file.exists())
                        assertTrue(bridge.mail.read(checkB.id).isEmpty())
                        assertEquals("引文已核对。", desk.read(checkA).last().message.content)
                    }
                } finally {
                    activity.setContent { }
                    main.idleFor(Duration.ofMillis(80))
                    scope.cancel()
                    engine.close()
                }
            }
        }
    }
}
