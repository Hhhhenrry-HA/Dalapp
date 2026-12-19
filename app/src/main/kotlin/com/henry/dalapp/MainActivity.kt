package com.henry.dalapp

import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.feature.settings.SpeechSettingsPreviewSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import com.henry.dalapp.feature.chat.ChatRemovalHost
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.henry.dalapp.feature.chat.ChatViewModel
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.RunningTaskChat
import com.henry.dalapp.feature.chat.TaskCenterScreen
import com.henry.dalapp.feature.remote.RemoteChatScreen
import com.henry.dalapp.feature.remote.RemoteConnectScreen
import com.henry.dalapp.feature.remote.RemoteViewModel
import com.henry.dalapp.feature.environment.EnvironmentsViewModel
import com.henry.dalapp.feature.environment.TerminalViewModel
import com.henry.dalapp.feature.environment.WorkspaceViewModel
import com.henry.dalapp.feature.settings.AppSettingsViewModel
import com.henry.dalapp.feature.settings.BackupViewModel
import com.henry.dalapp.feature.settings.DiagnosticsViewModel
import com.henry.dalapp.feature.extensions.McpViewModel
import com.henry.dalapp.feature.memory.MemoryViewModel
import com.henry.dalapp.feature.providers.ProvidersViewModel
import com.henry.dalapp.feature.extensions.SkillsViewModel
import com.henry.dalapp.feature.shell.ShellUiState
import com.henry.dalapp.feature.shell.ShellViewModel
import com.henry.dalapp.ui.navigation.Route
import com.henry.dalapp.ui.navigation.TASK_RUN_NOTIFICATION_PREFIX
import com.henry.dalapp.feature.settings.BackupScreen
import com.henry.dalapp.feature.settings.ImageGenerationScreen
import com.henry.dalapp.feature.settings.DeliverResponseSettingsScreen
import com.henry.dalapp.feature.settings.WebSearchSettingsScreen
import com.henry.dalapp.feature.chat.ChatScreen
import com.henry.dalapp.ui.screens.DalappDrawerContent
import com.henry.dalapp.feature.settings.DiagnosticsScreen
import com.henry.dalapp.feature.environment.EnvironmentsScreen
import com.henry.dalapp.feature.environment.RemoteAssistantEntry
import com.henry.dalapp.feature.extensions.McpServersScreen
import com.henry.dalapp.feature.memory.MemoryAndPersonaScreen
import com.henry.dalapp.feature.chat.MessageSearchScreen
import com.henry.dalapp.feature.providers.PresetsScreen
import com.henry.dalapp.ui.screens.SettingsHubScreen
import com.henry.dalapp.update.SettingsUpdateFooter
import com.henry.dalapp.update.ForegroundUpdates
import com.henry.dalapp.feature.settings.SettingsScreen
import com.henry.dalapp.feature.extensions.SkillsScreen
import com.henry.dalapp.feature.environment.TerminalScreen
import com.henry.dalapp.feature.environment.WorkspaceScreen
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    internal val taskNotifications get() = (application as DalappApplication).graph.taskAlerts as TaskNotifications
    internal var notificationTarget by mutableStateOf<TaskNotificationTarget?>(null)

    override fun onStart() {
        super.onStart()
        val controller = (application as DalappApplication).graph.taskController
        (controller as com.henry.dalapp.tasks.AndroidTasks).reconcile()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notificationTarget = taskNotifications.target(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) notificationTarget = taskNotifications.target(intent)
        enableEdgeToEdge()

        setContent {
            val shell: ShellViewModel = metroViewModel()
            val state by shell.uiState.collectAsStateWithLifecycle()
            DalappTheme(
                themeMode = state.settings.themeMode,
                dynamicColor = state.settings.dynamicColor,
                amoledDark = state.settings.amoledDark,
                staticPalette = state.settings.staticPalette,
                fontScale = state.settings.fontScale,
            ) {
                DeviceHost(onRemoteOpened = {
                    // 只在真正切到远程后退出环境页，取消登录或设备选择时仍回到原处。
                    if (shell.navigator.current == Route.Environments) shell.returnToChat()
                }) { chooseDevice ->
                    val chat = metroViewModel<ChatViewModel>().chat
                    Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                        AppContent(chooseDevice, shell, state, chat)
                        ChatRemovalHost(chat.removals)
                        ForegroundUpdates(shell.updateChecker, androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopCenter))
                    }
                }
            }
        }
    }

    @Composable
    private fun AppContent(chooseDevice: DshEntry?, shell: ShellViewModel, shellState: ShellUiState, chat: LocalChat) {
        val remote = if (chooseDevice == null) metroViewModel<RemoteViewModel>() else null
        val remoteState = remote?.state?.collectAsStateWithLifecycle()?.value
        val remoteConnections = remote?.connections?.collectAsStateWithLifecycle()?.value.orEmpty()
        val toast by shell.toast.collectAsStateWithLifecycle()
        val updateCheckState by shell.updateChecker.checkState.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val nav = shell.navigator
        val drawerState = androidx.compose.runtime.key(nav.chatReset) { rememberDrawerState(DrawerValue.Closed) }
        val focus = androidx.compose.ui.platform.LocalFocusManager.current
        val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
        LaunchedEffect(drawerState.targetValue) {
            if (drawerState.targetValue == DrawerValue.Open) {
                focus.clearFocus(force = true)
                keyboard?.hide()
            }
        }
        val scope = rememberCoroutineScope()
        val localTarget = notificationTarget as? TaskNotificationTarget.Local
        LaunchedEffect(localTarget) {
            if (localTarget != null) {
                if (drawerState.isOpen && nav.current == Route.Chat) drawerState.close()
                if (localTarget.sessionId.startsWith(TASK_RUN_NOTIFICATION_PREFIX)) {
                    nav.openTaskRun(localTarget.sessionId.removePrefix(TASK_RUN_NOTIFICATION_PREFIX))
                } else if (chat.openNotification(localTarget.sessionId)) shell.returnToChat()
                else chat.showToast("找不到这段对话，可能已经删除。")
                if (notificationTarget == localTarget) notificationTarget = null
            }
        }

        LaunchedEffect(toast) {
            toast?.let { msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                shell.clearToast()
            }
        }

        val openConversation: (String) -> Unit = { id ->
            chat.selectConversation(id)
            shell.returnToChat()
        }

        // 子页面覆盖聊天及其侧栏，普通返回保留抽屉位置。明确打开聊天时才重置。
        val chatDrawer: @Composable (@Composable () -> Unit) -> Unit = { chatContent ->
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = nav.current == Route.Chat,
                drawerContent = {
                    DalappDrawerContent(
                        state = shellState,
                        remote = remoteState,
                        remoteConnections = remoteConnections,
                        updateAction = {
                            val checker = shell.updateChecker
                            val install by checker.installState.collectAsStateWithLifecycle()
                            SettingsUpdateFooter(
                                checkState = updateCheckState,
                                installState = install,
                                onCheckUpdate = { checker.checkForUpdate() },
                                onStartUpdate = { checker.startInAppUpdate(context, it) },
                                onInstallReady = { checker.installApk(context, it) },
                                onCancelDownload = checker::cancelDownload,
                                compact = true,
                            )
                        },
                        remoteHint = chooseDevice?.let { stringResource(it.label) },
                        onSelectMode = { id ->
                            remote?.select(id)
                            shell.returnToChat()
                        },
                        onSelectConversation = { id ->
                            openConversation(id)
                            scope.launch { drawerState.close() }
                        },
                        onNewChat = {
                            chat.startNewConversation()
                            shell.returnToChat()
                            scope.launch { drawerState.close() }
                        },
                        onPinConversation = chat::togglePinConversation,
                        onDeleteConversation = chat::deleteConversation,
                        onRenameConversation = chat::renameConversation,
                        onOpenRemoteSession = { id ->
                            remote?.openSession(id)
                            shell.returnToChat()
                            scope.launch { drawerState.close() }
                        },
                        onNewRemoteSession = {
                            remote?.newSession()
                            shell.returnToChat()
                            scope.launch { drawerState.close() }
                        },
                        onNavigate = { dest ->
                            if (nav.current == Route.Chat) shell.navigate(dest)
                        },
                    )
                },
            ) {
                chatContent()
            }
            BackHandler(enabled = nav.current == Route.Chat && drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
        NavDisplay(
            backStack = nav.backStack,
            onBack = shell::navigateBack,
            entryProvider = entryProvider {
                entry<Route.Chat> {
                    chatDrawer {
                        // 远程模式：同一个主页面换成远程聊天；本机对话与它的数据互不相干
                        val rs = remoteState
                        if (rs != null) {
                            RemoteChatScreen(
                                state = rs,
                                onOpenDrawer = { scope.launch { drawerState.open() } },
                                onNewSession = remote::newSession,
                                onSend = remote::send,
                                onStop = remote::stop,
                                onRetrySend = remote::retrySend,
                                onDiscardSend = remote::discardSend,
                                onSelectModel = remote::selectModel,
                                onLoadOlder = remote::loadOlder,
                                onAnswerApproval = remote::answerApproval,
                                onAnswerQuestions = remote::answerQuestions,
                                onReLogin = { shell.navigate(Route.RemoteConnect) },
                            )
                        } else {
                            LocalChatEntry(chat, shell, chooseDevice?.open, onOpenDrawer = { scope.launch { drawerState.open() } })
                        }
                    }
                }

                entry<Route.Search> {
                    MessageSearchScreen(
                        conversations = shellState.conversations,
                        onSearch = chat::searchMessages,
                        onOpenConversation = openConversation,
                        onOpenHit = { hit ->
                            chat.openSearchHit(hit)
                            shell.returnToChat()
                        },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Speech> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val prefs by vm.settings.collectAsStateWithLifecycle()
                    val system = chat.speech.system
                    val source by system.speakingId.collectAsStateWithLifecycle()
                    com.henry.dalapp.feature.settings.SpeechSettingsScreen(
                        chat.speech.store, chat.speech.engine, prefs.ttsSpeechRate,
                        { rate -> vm.update { it.copy(ttsSpeechRate = rate) } }, shell::navigateBack,
                        systemPreviewActive = source == SpeechSettingsPreviewSource,
                        onSystemPreview = { system.speak(SpeechSettingsPreviewSource, it, prefs.ttsSpeechRate) },
                        onStopSystemPreview = { if (system.speakingId.value == SpeechSettingsPreviewSource) system.stop() },
                    )
                }
                entry<Route.Tasks> { taskRoute ->
                    val graph = (application as DalappApplication).graph
                    val chatState by chat.uiState.collectAsStateWithLifecycle()
                    val owner by chat.taskChatOwner.collectAsStateWithLifecycle()
                    val workspaces by graph.executionEnvironments.sshEnvironments.collectAsStateWithLifecycle()
                    val enabled by taskNotifications.enabled.collectAsStateWithLifecycle()
                    val permitted by taskNotifications.permission.collectAsStateWithLifecycle()
                    LifecycleResumeEffect(taskNotifications) {
                        taskNotifications.refreshPermission()
                        onPauseOrDispose { }
                    }
                    TaskCenterScreen(
                        controller = graph.taskController,
                        models = chatState.providerProfiles.flatMap { it.toPresets() },
                        workspaces = workspaces,
                        currentModelId = chatState.activePreset?.id,
                        currentWorkspaceId = shellState.settings.activeEnvironmentId,
                        currentApproval = chatState.activeApprovalMode,
                        runningChat = owner?.let { id ->
                            RunningTaskChat(
                                id = id,
                                title = shellState.conversations.find { it.id == id }?.title?.takeIf(String::isNotBlank),
                                awaitingApproval = if (id == chatState.currentConversation?.id) chatState.pendingApproval != null
                                else id == chatState.busyElsewhere && chatState.waitingElsewhere,
                            )
                        },
                        focusedRunId = taskRoute.runId,
                        notificationsAvailable = enabled && permitted,
                        onOpenNotifications = { shell.navigate(Route.TaskAlerts) },
                        onOpenConversation = { id ->
                            chat.openNotification(id).also { opened ->
                                if (opened) {
                                    if (remoteState != null) remote?.select(null)
                                    shell.returnToChat()
                                }
                            }
                        },
                        onStopChat = { id ->
                            (chat.taskChatOwner.value == id).also { isCurrent -> if (isCurrent) chat.stopTaskChat() }
                        },
                        onBack = shell::navigateBack,
                    )
                }
                entry<Route.TaskAlerts> {
                    TaskNotificationSettings(taskNotifications, shell::navigateBack)
                }
                entry<Route.WebSearch> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val settings by vm.settings.collectAsStateWithLifecycle()
                    WebSearchSettingsScreen(
                        settings.webSearch, vm::updateWebSearch, shell::navigateBack,
                        retryRead = if (settings.webSearchUnavailable) vm::retryProviderSettings else null,
                    )
                }
                entry<Route.ImageGeneration> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val settings by vm.settings.collectAsStateWithLifecycle()
                    ImageGenerationScreen(
                        settings.imageGen, vm::updateImageGeneration, shell::navigateBack,
                        retryRead = if (settings.imageGenUnavailable) vm::retryProviderSettings else null,
                    )
                }
                entry<Route.DeliverResponse> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val settings by vm.settings.collectAsStateWithLifecycle()
                    DeliverResponseSettingsScreen(settings.deliverResponse, vm::updateDeliverResponse, shell::navigateBack)
                }

                entry<Route.Backup> {
                    val vm: BackupViewModel = metroViewModel()
                    val busy by vm.busy.collectAsStateWithLifecycle()
                    BackupScreen(
                        busy = busy,
                        onExport = vm::export,
                        onImport = vm::import,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Presets> {
                    val vm: ProvidersViewModel = metroViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    PresetsScreen(
                        profiles = state.profiles,
                        activePresetId = state.activePresetId,
                        onBack = shell::navigateBack,
                        onSelectPreset = { preset ->
                            vm.selectPreset(preset)
                            shell.navigate(Route.Chat)
                        },
                        onSaveProfile = vm::saveProfile,
                        onDeleteProfile = vm::deleteProfile,
                        onFetchModels = vm::fetchModels,
                    )
                }

                entry<Route.MemoryPersona> {
                    val vm: MemoryViewModel = metroViewModel()
                    val profileEditor by vm.profileEditor.collectAsStateWithLifecycle()
                    val memories by vm.memories.collectAsStateWithLifecycle()
                    MemoryAndPersonaScreen(
                        profileEditor = profileEditor,
                        memories = memories,
                        onSearchMemories = vm::search,
                        onEditProfile = vm::editResidentProfile,
                        onSaveProfile = vm::saveResidentProfile,
                        onDiscardProfileDraft = vm::discardResidentProfileDraft,
                        onRetryProfile = vm::retryResidentProfile,
                        onSaveMemory = vm::save,
                        onDeleteMemory = vm::delete,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Skills> {
                    val vm: SkillsViewModel = metroViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    SkillsScreen(
                        skills = state.skills,
                        activeSkillIds = state.activeSkillIds,
                        isMutating = state.isMutating,
                        onSaveSkill = vm::save,
                        onToggleSkill = vm::toggleEnabled,
                        onDeleteSkill = vm::delete,
                        onGenerate = { vm.prepareGeneration(); shell.returnToChat() },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Mcp> {
                    val vm: McpViewModel = metroViewModel()
                    val servers by vm.servers.collectAsStateWithLifecycle()
                    val tools by vm.discoveredTools.collectAsStateWithLifecycle()
                    McpServersScreen(
                        servers = servers,
                        discoveredTools = tools,
                        onSaveServer = vm::save,
                        onDeleteServer = vm::delete,
                        onRefreshServer = vm::refreshTools,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Workspace> {
                    val vm: WorkspaceViewModel = metroViewModel()
                    val status by vm.status.collectAsStateWithLifecycle()
                    val memories by vm.memories.collectAsStateWithLifecycle()
                    WorkspaceScreen(
                        status = status,
                        memories = memories,
                        listEntries = vm::listEntries,
                        listRemoteEntries = vm::listRemoteEntries,
                        searchFiles = vm::searchFiles,
                        readFile = vm::readFile,
                        saveFile = vm::saveFile,
                        createDirectory = vm::createDirectory,
                        renameEntry = vm::renameEntry,
                        deleteEntry = vm::deleteEntry,
                        saveMemory = vm::saveMemory,
                        deleteMemory = vm::deleteMemory,
                        onQuoteToChat = { snippet ->
                            vm.quoteToChat(snippet)
                            shell.returnToChat()
                        },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Environments> {
                    val vm: EnvironmentsViewModel = metroViewModel()
                    val activeId by vm.activeEnvironmentId.collectAsStateWithLifecycle()
                    val sshEnvs by vm.sshEnvironments.collectAsStateWithLifecycle()
                    EnvironmentsScreen(
                        activeEnvironmentId = activeId,
                        sshEnvironments = sshEnvs,
                        remoteAssistants = listOfNotNull(chooseDevice?.let { entry ->
                            // Title names the thing, detail gives its state; no "DSH"/product jargon.
                            RemoteAssistantEntry(
                                "电脑上的助手",
                                if (entry.label == R.string.web_sign_in_dsh) "尚未连接" else "选择要打开的电脑",
                                entry.open,
                            )
                        }),
                        onSelectEnvironment = vm::select,
                        onSaveSsh = vm::saveSsh,
                        onDeleteSsh = vm::deleteSsh,
                        onTestSsh = vm::testSsh,
                        onOpenTerminal = { shell.navigate(Route.Terminal) },
                        onOpenFiles = { shell.navigate(Route.Workspace) },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Terminal> {
                    val vm: TerminalViewModel = metroViewModel()
                    val state by vm.state.collectAsStateWithLifecycle()
                    TerminalScreen(
                        state = state,
                        onConnect = vm::connect,
                        onSendCommand = vm::sendCommand,
                        onSendRaw = vm::sendRaw,
                        onClear = vm::clearOutput,
                        onCloseSession = vm::close,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Diagnostics> {
                    val vm: DiagnosticsViewModel = metroViewModel()
                    val usage by vm.usage.collectAsStateWithLifecycle()
                    val logs by vm.logs.collectAsStateWithLifecycle()
                    DiagnosticsScreen(
                        usage = usage,
                        logs = logs,
                        onClearLogs = vm::clearLogs,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Settings> {
                    val checker = shell.updateChecker
                    val installState by checker.installState.collectAsStateWithLifecycle()
                    SettingsHubScreen(shellState, shell::navigate, shell::navigateBack) {
                        SettingsUpdateFooter(
                            checkState = updateCheckState,
                            installState = installState,
                            onCheckUpdate = { checker.checkForUpdate() },
                            onStartUpdate = { checker.startInAppUpdate(context, it) },
                            onInstallReady = { checker.installApk(context, it) },
                            onCancelDownload = checker::cancelDownload,
                        )
                    }
                }

                entry<Route.RemoteConnect> {
                    if (remote == null) return@entry
                    val connecting by remote.connecting.collectAsStateWithLifecycle()
                    RemoteConnectScreen(
                        connections = remoteConnections,
                        connecting = connecting,
                        onConnect = { name, url, onError, onDone ->
                            remote.addConnection(name, url, onError) {
                                onDone()
                                shell.returnToChat()
                            }
                        },
                        onRename = remote::rename,
                        onDelete = remote::delete,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Appearance> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val settings by vm.settings.collectAsStateWithLifecycle()
                    SettingsScreen(
                        settings = settings,
                        onUpdate = vm::update,
                        onBack = shell::navigateBack,
                    )
                }
            },
        )
    }
}

/** 本机模式的聊天页。 */
@Composable
private fun LocalChatEntry(chat: LocalChat, shell: ShellViewModel, onConnectComputer: (() -> Unit)?, onOpenDrawer: () -> Unit) {
    val state by chat.uiState.collectAsStateWithLifecycle()
    val restored by chat.restored.collectAsStateWithLifecycle()
    if (!state.ready) {
        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize(),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            if (restored == false) {
                androidx.compose.material3.Button(onClick = chat::restoreEditors) {
                    androidx.compose.material3.Text("未能读取本机草稿，点此重试")
                }
            } else androidx.compose.material3.CircularProgressIndicator()
        }
        return
    }
    ChatScreen(
        state = state,
        onOpenDrawer = onOpenDrawer,
        onSend = chat::sendMessage,
        onStop = chat::stopGeneration,
        onSelectPreset = chat::selectPresetForCurrent,
        onSetReasoningLevel = chat::setReasoningLevel,
        onToggleApprovalMode = chat::toggleApprovalMode,
        onResolveApproval = chat::resolveApproval,
        onCompactContext = chat::compactCurrentConversation,
        onChooseThreshold = chat::setCompactPercent,
        onChooseCompactionPreset = chat::setCompactionPreset,
        onRegenerateHere = chat::regenerateHere,
        speech = chat.speech,
        onOpenSpeech = { shell.navigate(Route.Speech) },
        onOpenSkills = { shell.navigate(Route.Skills) },
        readingPositions = chat.readingPositions,
        onBranch = chat::branchFrom,
        onConnectComputer = onConnectComputer,
        onOpenConversation = chat::selectConversation,
        onTranslateMessage = chat::translateMessage,
        onDeleteMessage = chat::deleteMessage,
        onDismissError = chat::clearError,
        onConsumeDraftInsertion = chat::consumeDraftInsertion,
        onOpenWorkspace = { shell.navigate(Route.Workspace) },
        onOpenPresets = { shell.navigate(Route.Presets) },
        onBeginPicking = chat::beginPicking,
        onFinishPicking = chat::finishPicking,
        onFinishVoice = chat::finishVoice,
        onRemoveAttachment = chat::removeComposerAttachment,
        onToggleSpeak = chat::toggleSpeak,
        onConsumeJumpTarget = chat::consumeJumpTarget,
        onShowMessage = chat::showToast,
        onSaveImage = chat::saveImageToGallery,
    )
}

/** 从 Metro 依赖图取 ViewModel（作用域为 Activity，与改版前一致）。 */
@Composable
private inline fun <reified VM : ViewModel> metroViewModel(): VM {
    val app = LocalContext.current.applicationContext as DalappApplication
    return viewModel(factory = app.graph.metroViewModelFactory)
}
