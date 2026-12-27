package com.henry.dalapp.di

import android.app.Application
import android.content.ContentResolver
import androidx.lifecycle.ViewModel
import com.henry.dalapp.agent.AgentRunner
import com.henry.dalapp.agent.ContextCompactor
import com.henry.dalapp.agent.DirectLlmClient
import com.henry.dalapp.agent.ImageGenClient
import com.henry.dalapp.agent.McpHttpClient
import com.henry.dalapp.agent.WebToolsClient
import com.henry.dalapp.session.ChatSession
import com.henry.dalapp.session.ExecutionEnvironments
import com.henry.dalapp.session.GenerationState
import com.henry.dalapp.session.McpToolbox
import com.henry.dalapp.session.SettingsState
import com.henry.dalapp.session.SkillCatalog
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.DalappRepository
import com.henry.dalapp.update.UpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.SharingStarted
import com.henry.dalapp.media.AttachmentImporter
import com.henry.dalapp.media.GallerySaver
import com.henry.dalapp.media.SpeechOutput
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.DependencyGraph
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.MetroViewModelFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelGraph
import java.io.File
import kotlin.reflect.KClass

@DependencyGraph(AppScope::class)
interface AppGraph : ViewModelGraph {

    @DependencyGraph.Factory
    fun interface Factory {
        fun create(@Provides application: Application): AppGraph
    }

    @Provides @SingleIn(AppScope::class)
    fun updater(app: Application, scope: CoroutineScope): UpdateChecker = UpdateChecker(app, scope)

    @Provides fun contentResolver(app: Application): ContentResolver = app.contentResolver

    @Provides @SingleIn(AppScope::class)
    fun repository(app: Application): DalappRepository = DalappRepository.create(
        app,
        File(app.filesDir, "assistants"),
        File(app.filesDir, "skills"),
        File(app.filesDir, "attachments"),
        revokeWorkspaceAccess = { owners -> com.henry.dalapp.integration.WorkspaceAccess.of(app).revokeOwners(owners) },
    )

    @Provides @SingleIn(AppScope::class) fun llmClient(): DirectLlmClient = DirectLlmClient()
    @Provides @SingleIn(AppScope::class) fun agentRunner(llm: DirectLlmClient): AgentRunner = AgentRunner(llm)
    @Provides @SingleIn(AppScope::class) fun compactor(llm: DirectLlmClient): ContextCompactor = ContextCompactor(llm)
    @Provides @SingleIn(AppScope::class) fun mcpClient(): McpHttpClient = McpHttpClient()
    @Provides @SingleIn(AppScope::class) fun webTools(): WebToolsClient = WebToolsClient()

    @Provides @SingleIn(AppScope::class)
    fun imageGen(repo: DalappRepository): ImageGenClient =
        ImageGenClient(repo.attachmentStore.root, novelPortraitRenderer = com.henry.dalapp.media.androidNovelPortraitRenderer)

    @Provides @SingleIn(AppScope::class)
    fun attachmentImporter(resolver: ContentResolver, repo: DalappRepository): AttachmentImporter =
        AttachmentImporter(resolver, repo.attachmentStore)

    @Provides @SingleIn(AppScope::class)
    fun gallerySaver(resolver: ContentResolver, repo: DalappRepository): GallerySaver =
        GallerySaver(resolver, repo.attachmentStore)

    @Provides @SingleIn(AppScope::class)
    fun speechStore(app: Application): com.henry.dalapp.speech.SpeechStore = com.henry.dalapp.speech.SpeechStore(app)
    @Provides fun speechEngine(app: Application, store: com.henry.dalapp.speech.SpeechStore): com.henry.dalapp.speech.SpeechEngine =
        com.henry.dalapp.speech.SpeechEngine(app, store)
    val taskAlerts: com.henry.dalapp.session.TaskAlerts
    @Provides @SingleIn(AppScope::class) fun notifications(app: Application): com.henry.dalapp.session.TaskAlerts =
        com.henry.dalapp.TaskNotifications(app)

    @Provides @SingleIn(AppScope::class)
    fun fleet(app: Application, repo: DalappRepository, scope: CoroutineScope, catalog: SkillCatalog,
              speech: com.henry.dalapp.speech.SpeechStore): com.henry.dalapp.storage.HostFleet =
        com.henry.dalapp.storage.HostFleet(app, repo, scope, catalog, flow<com.henry.dalapp.speech.TtsConfig?> {
            speech.load()
            emitAll(speech.config.map { it.tts })
        }.retryWhen { error, _ ->
            if (error !is com.henry.dalapp.speech.SpeechException) return@retryWhen false
            // The initial in-memory defaults do not establish that the stored service was deleted.
            emit(null)
            delay(5_000)
            true
        }.shareIn(scope, SharingStarted.Eagerly, replay = 1))

    @Provides @SingleIn(AppScope::class)
    fun phoneHome(app: Application, scope: CoroutineScope, repo: DalappRepository,
                  chat: com.henry.dalapp.feature.chat.LocalChat): com.henry.dalapp.storage.PhoneHome =
        com.henry.dalapp.storage.PhoneHomeService(app, scope, repo, chat.phoneTurns)

    @Provides @SingleIn(AppScope::class)
    fun familyAccess(app: Application, scope: CoroutineScope): com.henry.dalapp.storage.FamilyAccess =
        com.henry.dalapp.storage.FamilyAccess(app, scope)

    val family: com.henry.dalapp.storage.FamilyAccess
    val storage: DalappRepository
    val localChat: com.henry.dalapp.feature.chat.LocalChat
    val executionEnvironments: ExecutionEnvironments
    val taskController: com.henry.dalapp.tasks.TaskController

    @Provides @SingleIn(AppScope::class)
    fun scheduledTasks(app: Application, repo: DalappRepository, generation: GenerationState, scope: CoroutineScope,
                       alerts: com.henry.dalapp.session.TaskAlerts, messages: UiMessages): com.henry.dalapp.tasks.TaskController =
        com.henry.dalapp.tasks.AndroidTasks(app, repo.taskStore, generation, scope, alerts as com.henry.dalapp.TaskNotifications, messages)

    val generationHost: com.henry.dalapp.session.GenerationHost
    @Provides @SingleIn(AppScope::class)
    fun generationHost(app: Application): com.henry.dalapp.session.GenerationHost = com.henry.dalapp.GenerationServiceHost(app)

    @Provides @SingleIn(AppScope::class) fun speechOutput(app: Application): SpeechOutput = SpeechOutput(app)

    /** 进程级协程作用域：共享状态的热流挂在这里，不随页面销毁。 */
    @Provides @SingleIn(AppScope::class)
    fun appScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides @SingleIn(AppScope::class) fun uiMessages(): UiMessages = UiMessages()
    @Provides @SingleIn(AppScope::class) fun generationState(): GenerationState = GenerationState()

    @Provides @SingleIn(AppScope::class)
    fun settingsState(repo: DalappRepository, scope: CoroutineScope): SettingsState = SettingsState(repo, scope)

    @Provides @SingleIn(AppScope::class)
    fun chatSession(repo: DalappRepository, settings: SettingsState, generation: GenerationState, scope: CoroutineScope): ChatSession =
        ChatSession(repo, settings, generation, scope)

    @Provides @SingleIn(AppScope::class)
    fun executionEnvironments(repo: DalappRepository, scope: CoroutineScope,
                              fleet: com.henry.dalapp.storage.HostFleet): ExecutionEnvironments =
        ExecutionEnvironments(repo, scope, fleet)

    @Provides @SingleIn(AppScope::class) fun skillCatalog(repo: DalappRepository): SkillCatalog = SkillCatalog(repo)

    @Provides @SingleIn(AppScope::class)
    fun mcpToolbox(repo: DalappRepository, client: McpHttpClient, scope: CoroutineScope): McpToolbox =
        McpToolbox(repo, client, scope)

}

@Inject
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
class DalappViewModelFactory(
    override val viewModelProviders: Map<KClass<out ViewModel>, () -> ViewModel>,
    override val assistedFactoryProviders: Map<KClass<out ViewModel>, () -> ViewModelAssistedFactory>,
    override val manualAssistedFactoryProviders: Map<KClass<out ManualViewModelAssistedFactory>, () -> ManualViewModelAssistedFactory>,
) : MetroViewModelFactory()
