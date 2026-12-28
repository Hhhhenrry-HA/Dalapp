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
        override suspend fun <T> run(progress: GenerationProgress, requestStop: (() -> Unit)?, block: suspend () -> T) = block()
        override fun update(progress: GenerationProgress) = Unit
    }

    private class Samples(private val summary: Boolean) : LlmAdapter {
        val replies = mutableListOf<String>()
        var finish = CompletableDeferred<Unit>()
        @Volatile var returned = 0L

        override suspend fun fetchModels(preset: ModelPreset): List<String> = error("Unexpected discovery")

        override suspend fun streamChat(request: LlmChatRequest, onDraft: (StreamDraft) -> Unit): LlmChatResult {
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

    // Opening a service in settings must never select it for someone. The
    // original chat ring and editor must agree, or the next send can be misrouted.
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
                    val models = AssistantModels(AndroidResident { home }, messages)
                    val repo = DalappRepository.create(app, models, base.resolve("people"), base.resolve("skills"), base.resolve("files"))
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
                        chat.sendMessage(input)
                        await { chat.uiState.value.isGenerating && chat.uiState.value.streamingMessage?.content == "这份周报" }
                        chatModel.finish.complete(Unit)
                        await { !generation.isBusy(who) && chat.uiState.value.runId == null && !chat.uiState.value.isGenerating &&
                            chat.uiState.value.streamingMessage == null && chat.uiState.value.messages.lastOrNull()?.content == chatModel.replies.last() }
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
