package com.henry.dalapp

import android.content.Intent
import com.henry.dalapp.integration.*
import android.os.Bundle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.henry.dalapp.feature.settings.SpeechSettingsPreviewSource
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.henry.dalapp.feature.chat.ChatViewModel
import com.henry.dalapp.ui.screens.CreateAssistantDialog
import com.henry.dalapp.feature.chat.LocalChat
import com.henry.dalapp.feature.chat.RunningTaskChat
import com.henry.dalapp.feature.chat.TaskCenterScreen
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
import com.henry.dalapp.feature.settings.BackupScreen
import com.henry.dalapp.feature.settings.ImageGenerationScreen
import com.henry.dalapp.feature.settings.ImageGenSetupViewModel
import com.henry.dalapp.feature.settings.DeliverResponseSettingsScreen
import com.henry.dalapp.feature.settings.WebSearchSettingsScreen
import com.henry.dalapp.feature.chat.ChatScreen
import com.henry.dalapp.feature.chat.browser.BrowserSettingsScreen
import com.henry.dalapp.ui.screens.DalappDrawerContent
import com.henry.dalapp.feature.settings.DiagnosticsScreen
import com.henry.dalapp.feature.environment.EnvironmentsScreen
import com.henry.dalapp.feature.environment.DshWebEntry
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

    // Dalapp has a single task/activity. A dialog, a split-screen focus change or switching
    // between the WebView, settings and chat does not mean the app has left the screen.
    override fun onStart() {
        taskNotifications.setAppVisible(true)
        super.onStart()
    }

    override fun onStop() {
        if (!isChangingConfigurations) taskNotifications.setAppVisible(false)
        super.onStop()
    }

    private val entries by lazy { androidx.lifecycle.ViewModelProvider(this)[SystemEntryCoordinator::class.java] }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        entries.receive(this, intent)
        notificationTarget = taskNotifications.target(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.henry.dalapp.feature.chat.browser.initializeAssistantBrowser(applicationContext)
        entries.restore(this)
        if (savedInstanceState == null) {
            entries.receive(this, intent)
            notificationTarget = taskNotifications.target(intent)
        }
        enableEdgeToEdge()

        val graph = (application as DalappApplication).graph
        setContent {
            var storageReady by androidx.compose.runtime.remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(storageReady) {
                if (storageReady != null) return@LaunchedEffect
                try {
                    graph.storage.openStorage()
                    storageReady = true
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    android.util.Log.e("Dalapp", "Cannot open local storage (${e.javaClass.simpleName})")
                    storageReady = false
                }
            }
            if (storageReady != true) {
                androidx.compose.material3.Surface(androidx.compose.ui.Modifier.fillMaxSize()) {
                    Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                        if (storageReady == null) androidx.compose.material3.CircularProgressIndicator()
                        else androidx.compose.foundation.layout.Column(
                            modifier = androidx.compose.ui.Modifier.padding(24.dp),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                        ) {
                            androidx.compose.material3.Text(stringResource(R.string.local_storage_unavailable))
                            androidx.compose.material3.TextButton(onClick = { storageReady = null }) {
                                androidx.compose.material3.Text(stringResource(R.string.local_storage_retry))
                            }
                        }
                    }
                }
                return@setContent
            }
            androidx.lifecycle.compose.LifecycleStartEffect(graph) {
                (graph.taskController as com.henry.dalapp.tasks.AndroidTasks).reconcile()
                onStopOrDispose { }
            }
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
                    // 只在真正切到远程后退出设备管理页，取消登录或设备选择时仍回到原处。
                    if (shell.navigator.current == Route.Environments) shell.returnToChat()
                }) { chooseDevice ->
                    val chatViewModel: ChatViewModel = metroViewModel()
                    Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                        AppContent(chooseDevice, shell, state, chatViewModel)
                        ChatRemovalHost(chatViewModel.chat.removals)
                        ForegroundUpdates(shell.updateChecker, androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopCenter))
                    }
                }
            }
        }
    }

    @Composable
    private fun AppContent(chooseDevice: DshEntry, shell: ShellViewModel, shellState: ShellUiState, chatViewModel: ChatViewModel) {
        val chat = chatViewModel.chat
        val fleet = chat.fleet
        val devices by fleet.devices.collectAsStateWithLifecycle()
        val storageIssue by fleet.storageFailed.collectAsStateWithLifecycle()
        var hosted by rememberSaveable { mutableStateOf<String?>(null) }
        var selectedGroup by rememberSaveable { mutableStateOf<String?>(null) }
        var createGroup by rememberSaveable { mutableStateOf(false) }
        val groups = chat.groups
        val groupRoster by groups.roster.collectAsStateWithLifecycle()
        val groupThreads = groupRoster.orEmpty()
        val groupActivity by groups.activity.collectAsStateWithLifecycle()
        val activeGroup = groupThreads.firstOrNull { it.id == selectedGroup }
        var initialHost by rememberSaveable { mutableStateOf<String?>(null) }
        val activeHost = com.henry.dalapp.host.HostedId.parse(hosted)
        val device = devices.values.singleOrNull { it.serverId == activeHost?.server && it.paired }
        LaunchedEffect(storageIssue) { if (storageIssue) chat.showToast(getString(R.string.host_storage_issue)) }
        LaunchedEffect(fleet) {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                fleet.observeForeground()
            }
        }
        val chatState by chat.uiState.collectAsStateWithLifecycle()
        val pairingReady by fleet.storageReady.collectAsStateWithLifecycle()
        val hostedSidebarIds = devices.values.filter { it.paired }.flatMap { host ->
            host.assistants.map { com.henry.dalapp.host.HostedId(host.serverId, it.id) }
        }
        val localSidebarIds = shellState.conversations.map { it.id }.toSet()
        LaunchedEffect(pairingReady, storageIssue, chatState.ready, localSidebarIds, hostedSidebarIds) {
            if (pairingReady && !storageIssue && chatState.ready && !fleet.storageFailed.value && devices == fleet.devices.value) {
                try { chat.reconcileAssistantSidebar(hostedSidebarIds) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { chat.showToast(getString(R.string.drawer_assistant_order_failed)) }
            }
        }
        val systemDrafts by chat.systemDrafts.collectAsStateWithLifecycle()
        val creation by chatViewModel.creation.collectAsStateWithLifecycle()
        var createDialog by rememberSaveable { mutableStateOf(false) }
        var installingForDraft by rememberSaveable { mutableStateOf(false) }
        val phoneAssistants = shellState.conversations.associate { it.id to it.title }
        val phoneLabel = stringResource(R.string.host_phone)
        val availableGroupMembers = androidx.compose.runtime.remember(shellState.conversations, devices, phoneLabel, chatState.ready) {
            groupCandidates(shellState.conversations, devices.values, phoneLabel, chatState.ready)
        }
        val toast by shell.toast.collectAsStateWithLifecycle()
        val updateCheckState by shell.updateChecker.checkState.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val nav = shell.navigator
        val inLocalChat = nav.current == Route.Chat && hosted == null && selectedGroup == null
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
        suspend fun openLocalRecord(id: String): Boolean {
            groups.groupForNotification(id)?.let {
                selectedGroup = it
                hosted = null
                shell.returnToChat()
                return true
            }
            var journal = false
            val opened = chat.openRecord(id) {
                journal = true
                shell.navigate(Route.TaskJournal(it))
            }
            if (opened && !journal) {
                selectedGroup = null
                hosted = null
                shell.returnToChat()
            }
            return opened
        }
        val localTarget = notificationTarget as? TaskNotificationTarget.Local
        LaunchedEffect(localTarget) {
            if (localTarget != null) {
                if (drawerState.isOpen && nav.current == Route.Chat) drawerState.close()
                if (localTarget.taskRunId != null) {
                    nav.openTaskRun(localTarget.taskRunId)
                } else if (!openLocalRecord(localTarget.sessionId)) {
                    chat.showToast("找不到这段对话，可能已经删除。")
                }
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
            selectedGroup = null
            hosted = com.henry.dalapp.host.HostedId.parse(id)?.key
            if (hosted == null) chat.selectConversation(id)
            shell.returnToChat()
        }
        val targets = androidx.compose.runtime.remember(shellState.conversations, devices, groupThreads) {
            systemTargets(shellState.conversations, devices.values, groupThreads)
        }
        val fleetLoaded by fleet.storageReady.collectAsStateWithLifecycle()
        val completeRoster = chatState.ready && groupRoster != null && shellState.rosterLoaded && fleetLoaded &&
            !storageIssue && devices == fleet.devices.value && !fleet.storageFailed.value
        SystemShortcuts(targets, snapshotComplete = completeRoster,
            preserveServers = devices.values.filter { it.paired && (!it.online || !it.rosterConfirmed) }.mapTo(mutableSetOf()) { it.serverId })
        LaunchedEffect(nav.current) {
            if (nav.current != Route.Backup && nav.current != Route.Skills) entries.leaveImport()
        }
        entries.Present(targets, chatState.ready, chat,
            onSkill = { shell.navigate(Route.Skills) }, onBackup = { shell.navigate(Route.Backup) },
            onDevice = { shell.navigate(Route.Environments) }) { target ->
            createDialog = false
            createGroup = false
            if (target.destination == com.henry.dalapp.feature.chat.SystemDestination.GROUP) {
                selectedGroup = target.id.removePrefix("group:")
                hosted = null
                shell.returnToChat()
            } else openConversation(target.id)
        }
        val replyTargets by taskNotifications.replyDraftTargets.collectAsStateWithLifecycle()
        val editor = chatState.media.draft
        LaunchedEffect(replyTargets, inLocalChat, chatState.ready, editor.owner, editor.saving) {
            val owner = editor.owner ?: return@LaunchedEffect
            if (inLocalChat && chatState.ready && !editor.saving && owner in replyTargets && chat.isSelected(owner)) {
                taskNotifications.takeReplyDraft(owner) { text ->
                    chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(owner, text)).also { accepted ->
                        if (accepted) chat.showToast(getString(R.string.entry_reply_recovered))
                    }
                }
            }
        }
        val assistance = com.henry.dalapp.feature.environment.HostSetupAssistance(
            phoneAssistants = shellState.conversations.filter { it.isAssistant }.associate { it.id to it.title },
            askInChat = { assistant, text -> chat.prefillDraft(assistant, text); openConversation(assistant) },
            repo = (application as DalappApplication).graph.storage,
        )

        fun returnToDraft(prepared: Boolean) {
            if (prepared) { selectedGroup = null; hosted = null; shell.returnToChat() }
            else chat.showToast(context.getString(R.string.assistant_draft_needs_owner))
        }

        val openRecordedConversation: suspend (String) -> Boolean = { id ->
            if (com.henry.dalapp.host.HostedId.parse(id) != null) {
                openConversation(id)
                true
            } else openLocalRecord(id)
        }
        LaunchedEffect(creation) {
            if (creation == ChatViewModel.Creation.COMPLETE) {
                selectedGroup = null
                createDialog = false
                hosted = null
                shell.returnToChat()
                chatViewModel.clearCreation()
            }
        }
        LaunchedEffect(nav.current) {
            if (nav.current == Route.Chat) installingForDraft = false
        }
        if (createDialog) CreateAssistantDialog(
            submission = creation, fleet = fleet, initialHost = initialHost,
            onHosted = { createDialog = false; openConversation(it) },
            onDismiss = { createDialog = false; chatViewModel.clearCreation() },
            onCreate = chatViewModel::createAssistant,
            visible = !installingForDraft || nav.current == Route.Chat,
            onInstallBackend = { installingForDraft = true; shell.navigate(Route.Environments) },
        )
        val openCreate: () -> Unit = { initialHost = null; createDialog = true }
        if (createGroup) com.henry.dalapp.feature.chat.GroupProfileDialog(
            candidates = availableGroupMembers, initial = null, onClose = { createGroup = false },
            onSave = { profile -> groups.create(profile) { id ->
                createGroup = false
                selectedGroup = id
                hosted = null
                shell.returnToChat()
                scope.launch { drawerState.close() }
            } },
        )
        val createHosted: (String) -> Unit = {
            initialHost = it
            if (installingForDraft) {
                hosted = null
                shell.returnToChat()
                installingForDraft = false
            }
            createDialog = true
        }
        val setup by chat.setupRequest.collectAsStateWithLifecycle()
        val savedDevices by fleet.servers.collectAsStateWithLifecycle()
        val setupWindow = when {
            nav.current != Route.Chat || hosted != null || createDialog || createGroup -> null
            selectedGroup != null -> activeGroup?.let { com.henry.dalapp.agent.groupConversation(it.id) }
            else -> chatState.currentConversation?.id?.takeIf { chatState.ready && chat.isSelected(it) }
        }
        androidx.compose.runtime.DisposableEffect(chat, setupWindow) {
            chat.bindSetupWindow(setupWindow)
            onDispose { chat.bindSetupWindow(null) }
        }
        setup?.let { request ->
            if (setupWindow == request.first) {
                fun clear() { chat.setupRequest.compareAndSet(request, null) }
                val selected = savedDevices.singleOrNull { it.name == request.second }
                if (selected != null) com.henry.dalapp.feature.environment.HostSetupDialog(
                    fleet, selected, onDismiss = { clear() },
                    onCreateHosted = { clear(); createHosted(it) },
                    onOpenProviders = { clear(); shell.navigate(Route.Presets) },
                    assistance = assistance,
                    onEditConnection = { clear(); shell.navigate(Route.Environments) },
                    onChooseAnotherServer = { clear(); shell.navigate(Route.Environments) },
                ) else androidx.compose.material3.AlertDialog(
                    onDismissRequest = { clear() }, title = { androidx.compose.material3.Text(stringResource(com.henry.dalapp.feature.environment.R.string.host_setup)) },
                    text = { androidx.compose.material3.Text(stringResource(R.string.host_setup_select)) },
                    confirmButton = { androidx.compose.material3.TextButton(onClick = { clear(); shell.navigate(Route.Environments) }) {
                        androidx.compose.material3.Text(stringResource(R.string.host_choose_device))
                    } },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { clear() }) {
                        androidx.compose.material3.Text(stringResource(R.string.drawer_cancel))
                    } },
                )
            }
        }
        val openRecipient: (String) -> Unit = { id ->
            scope.launch {
                if (!openRecordedConversation(id)) chat.showToast(context.getString(R.string.assistant_recipient_missing))
            }
        }

        // 子页面覆盖聊天及其侧栏，普通返回保留抽屉位置。明确打开聊天时才重置。
        val chatDrawer: @Composable (@Composable () -> Unit) -> Unit = { chatContent ->
            ModalNavigationDrawer(
                drawerState = drawerState,
                gesturesEnabled = nav.current == Route.Chat,
                drawerContent = {
                    DalappDrawerContent(
                        state = shellState,
                        activities = chatState.activities,
                        localReady = chatState.ready,
                        hosts = devices.values, selectedHost = hosted,
                        groups = groupThreads, selectedGroup = selectedGroup,
                        onSelectGroup = { id ->
                            selectedGroup = id
                            hosted = null
                            shell.returnToChat()
                            scope.launch { drawerState.close() }
                        },
                        onCreateGroup = { createGroup = true },
                        updateAction = {
                            val checker = shell.updateChecker
                            val install by checker.installState.collectAsStateWithLifecycle()
                            SettingsUpdateFooter(
                                checkState = updateCheckState,
                                installState = install,
                                onCheckUpdate = { checker.checkForUpdate() },
                                onStartUpdate = checker::startInAppUpdate,
                                onInstallReady = { checker.installApk(context, it) },
                                onCancelDownload = checker::cancelDownload,
                                compact = true,
                            )
                        },
                        onSelectConversation = { id ->
                            openConversation(id)
                            scope.launch { drawerState.close() }
                        },
                        onCreateAssistant = openCreate,
                        onMoveAssistant = { id, upward, visible ->
                            scope.launch {
                                try { chat.moveAssistantInSidebar(id, upward, visible) }
                                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (_: Exception) { chat.showToast(getString(R.string.drawer_assistant_order_failed)) }
                            }
                        },
                        onDeleteConversation = chat::deleteConversation,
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
                        androidx.compose.runtime.key(activeHost?.key, activeGroup?.id,
                            chatState.currentConversation?.id.takeIf { activeHost == null && activeGroup == null }) {
                            com.henry.dalapp.feature.chat.ChatMediaHost(chat.speech, active = nav.current == Route.Chat) {
                                if (activeGroup != null) {
                                    androidx.compose.runtime.key(activeGroup.id) {
                                        com.henry.dalapp.feature.chat.GroupChatScreen(
                                            thread = activeGroup, activity = groupActivity[activeGroup.id], candidates = availableGroupMembers,
                                            systemDraft = systemDrafts["group:${activeGroup.id}"],
                                            onSystemDraftConsumed = { chat.consumeSystemDraft("group:${activeGroup.id}", it) },
                                            groups = groups, onOpenDrawer = { scope.launch { drawerState.open() } },
                                            onDeleted = { if (selectedGroup == activeGroup.id) selectedGroup = null },
                                        )
                                    }
                                } else if (activeHost != null) {
                                    androidx.compose.runtime.key(activeHost.key) {
                                        if (device != null) com.henry.dalapp.feature.chat.HostedChatScreen(
                                            fleet = fleet, sshId = device.sshId, target = activeHost,
                                            systemDraft = systemDrafts[activeHost.key],
                                            onSystemDraftConsumed = { chat.consumeSystemDraft(activeHost.key, it) },
                                            onOpenDrawer = { scope.launch { drawerState.open() } },
                                            onOpenProviders = { shell.navigate(Route.Presets) }, onDeleted = { hosted = null },
                                            onOpenRecipient = openRecipient, speech = chat.speech,
                                            onWorkspace = { shell.navigate(Route.HostedWorkspace(device.sshId, activeHost.server, activeHost.assistant)) },
                                            onMemory = { shell.navigate(Route.HostedMemory(activeHost.key)) },
                                            onSkills = { shell.navigate(Route.HostedSkills(activeHost.key)) }, onSpeech = { shell.navigate(Route.Speech) },
                                        ) else Box(androidx.compose.ui.Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                                            androidx.compose.material3.TextButton(onClick = { scope.launch { drawerState.open() } }) {
                                                androidx.compose.material3.Text(stringResource(R.string.host_offline))
                                            }
                                        }
                                    }
                                } else {
                                    fun displayedChat() = chatState.currentConversation?.id?.takeIf {
                                        chatState.ready && nav.current == Route.Chat && hosted == null && selectedGroup == null &&
                                            notificationTarget == null && !drawerState.isOpen && chat.isSelected(it)
                                    }
                                    val chatId = displayedChat()
                                    LifecycleResumeEffect(chatId) {
                                        // Recheck after onNewIntent: the prior composition may still show the old
                                        // transcript while Room loads the selected assistant.
                                        if (chatId != null && chatId == displayedChat()) taskNotifications.chatOpened(chatId)
                                        onPauseOrDispose { }
                                    }
                                    LocalChatEntry(chat, chatState, shell,
                                        onOpenDrawer = { scope.launch { drawerState.open() } },
                                        onCreateAssistant = openCreate, onOpenConversation = openRecipient)
                                }
                            }
                        }
                    }
                }

                entry<Route.Search> { route ->
                    MessageSearchScreen(
                        conversations = if (route.ownerId == null) shellState.conversations else emptyList(),
                        onlyMessages = route.ownerId != null,
                        onSearch = { query -> chat.searchMessages(query, route.ownerId) },
                        onOpenConversation = openConversation,
                        onOpenHit = { hit ->
                            selectedGroup = null
                            hosted = null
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
                entry<Route.TaskJournal> { route ->
                    val stream = androidx.compose.runtime.remember(chat, route.id) { chat.taskJournal(route.id) }
                    val state by stream.collectAsStateWithLifecycle(initialValue = com.henry.dalapp.feature.chat.ChatUiState())
                    if (state.ready && state.currentConversation == null) {
                        LaunchedEffect(route.id) {
                            if (nav.current == route) {
                                chat.showToast(getString(com.henry.dalapp.feature.chat.R.string.local_tasks_journal_missing))
                                shell.navigateBack()
                            }
                        }
                    } else com.henry.dalapp.feature.chat.ChatMediaHost(chat.speech, active = nav.current == route) {
                        LocalChatEntry(chat, state, shell, onOpenDrawer = shell::navigateBack,
                            onCreateAssistant = openCreate, onOpenConversation = openRecipient)
                    }
                }
                entry<Route.Tasks> { taskRoute ->
                    val graph = (application as DalappApplication).graph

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
                        currentApproval = chatState.activeApprovalMode,
                        currentAssistantId = chatState.currentConversation?.takeIf { it.isAssistant }?.id,
                        assistantNames = shellState.conversations.associate { it.id to it.title },
                        runningChats = chatState.activities.entries.filterNot { it.value.scheduled || com.henry.dalapp.host.HostedId.parse(it.key) != null }.map { (id, activity) ->
                            RunningTaskChat(id, shellState.conversations.find { it.id == id }?.title?.takeIf(String::isNotBlank), activity)
                        } + devices.values.filter { it.online }.flatMap { host -> host.assistants.mapNotNull { assistant ->
                            val run = assistant.active ?: return@mapNotNull null
                            val id = com.henry.dalapp.host.HostedId(host.serverId, assistant.id).key
                            RunningTaskChat(id, getString(R.string.host_lives_on, assistant.name, host.name),
                                com.henry.dalapp.feature.chat.AssistantActivity("$id/${run.id}", assistant.name,
                                    if (run.status == "APPROVAL") com.henry.dalapp.session.GenerationPhase.APPROVAL
                                    else com.henry.dalapp.session.GenerationPhase.GENERATING,
                                    fromName = run.issuer.ifBlank { null }, conversationId = id))
                        } },
                        focusedRunId = taskRoute.runId,
                        notificationsAvailable = enabled && permitted,
                        onOpenNotifications = { shell.navigate(Route.TaskAlerts) },
                        onOpenConversation = openRecordedConversation,
                        onDeleteTaskJournal = chat::deleteTaskJournal,
                        onStopChat = { token ->
                            val id = com.henry.dalapp.host.HostedId.parse(token.substringBefore('/'))
                            val target = devices.values.singleOrNull { it.serverId == id?.server && it.paired }
                            if (id == null) chat.stopRun(token) else if (target == null) false else {
                                scope.launch {
                                    try {
                                        fleet.request(target.sshId, com.henry.dalapp.host.HostRequest("stop", id.server,
                                            assistantId = id.assistant, runId = token.substringAfter('/')))
                                        fleet.refresh(target.sshId)
                                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                    catch (_: Exception) { chat.showToast(getString(R.string.host_stop_unknown)) }
                                }
                                true
                            }
                        },
                        onBack = shell::navigateBack,
                    )
                }
                entry<Route.SystemIntegration> { SystemIntegrationScreen(targets, shell::navigateBack) }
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
                entry<Route.BrowserSettings> {
                    BrowserSettingsScreen(onBack = shell::navigateBack, assistants = phoneAssistants)
                }
                entry<Route.ImageGeneration> {
                    val vm: AppSettingsViewModel = metroViewModel()
                    val setup: ImageGenSetupViewModel = metroViewModel()
                    val settings by vm.settings.collectAsStateWithLifecycle()
                    val testDraw by setup.testDraw.collectAsStateWithLifecycle()
                    val models by setup.models.collectAsStateWithLifecycle()
                    ImageGenerationScreen(
                        settings.imageGen, vm::updateImageGeneration, setup, testDraw, models, shell::navigateBack,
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
                    val request = entries.head
                    BackupScreen(
                        incoming = entries.backupImport, consumed = { request?.let { entries.finish(it.id) } }, busy = busy,
                        onExport = vm::export,
                        onImport = vm::import,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Presets> {
                    val vm: ProvidersViewModel = metroViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    PresetsScreen(
                        fleet = fleet,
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
                    MemoryAndPersonaScreen(vm = vm, onBack = shell::navigateBack, hosted = activeHost, fleet = fleet)
                }

                entry<Route.HostedMemory> { route ->
                    val vm: MemoryViewModel = metroViewModel()
                    MemoryAndPersonaScreen(vm, shell::navigateBack, hosted = checkNotNull(com.henry.dalapp.host.HostedId.parse(route.key)), fleet = fleet)
                }
                entry<Route.HostedSkills> { route ->
                    val target = checkNotNull(com.henry.dalapp.host.HostedId.parse(route.key))
                    com.henry.dalapp.feature.extensions.HostedSkillsScreen(fleet, target,
                        onGenerate = { owner, text ->
                            owner == target && chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(owner.key, text)).also {
                                if (it) openConversation(owner.key)
                            }
                        }, onOpenCatalog = { shell.navigate(Route.Skills) }, onBack = shell::navigateBack)
                }
                entry<Route.Skills> {
                    val vm: SkillsViewModel = metroViewModel()
                    val state by vm.uiState.collectAsStateWithLifecycle()
                    val request = entries.head
                    SkillsScreen(
                        incoming = entries.skillImport, consumed = { request?.let { entries.finish(it.id) } }, skills = state.skills,
                        activeSkillIds = state.activeSkillIds,
                        isMutating = state.isMutating,
                        onSaveSkill = vm::save,
                        onToggleSkill = vm::toggleEnabled,
                        onDeleteSkill = vm::delete,
                        onGenerate = { returnToDraft(vm.prepareGeneration()) },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Mcp> {
                    val vm: McpViewModel = metroViewModel()
                    val servers by vm.servers.collectAsStateWithLifecycle()
                    val tools by vm.discoveredTools.collectAsStateWithLifecycle()
                    McpServersScreen(
                        sshMcp = vm.sshMcp,
                        servers = servers,
                        discoveredTools = tools,
                        onSaveServer = vm::save,
                        onDeleteServer = vm::delete,
                        onRefreshServer = vm::refreshTools,
                        onTestServer = vm::test,
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.HostedWorkspace> { route ->
                    val owner = com.henry.dalapp.host.HostedId(route.serverId, route.assistantId).key
                    fun append(text: String = "", files: List<android.net.Uri> = emptyList()) {
                        if (chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(owner, text, files))) openConversation(owner)
                        else chat.showToast(getString(R.string.integration_incoming_rejected))
                    }
                    com.henry.dalapp.feature.environment.HostedWorkspaceScreen(
                        fleet, route.sshId, route.serverId, route.assistantId,
                        onQuoteToChat = { append(text = it) }, onAttachToChat = { append(files = listOf(it)) },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Workspace> { route ->
                    val vm: WorkspaceViewModel = metroViewModel()
                    WorkspaceScreen(
                        vm = vm,
                        assistantId = route.assistantId, sshId = route.sshId,
                        onAttachToChat = route.assistantId?.let { id -> { uri ->
                            if (chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(id, files = listOf(uri)))) openConversation(id)
                            else chat.showToast(getString(R.string.integration_incoming_rejected))
                        } },
                        onQuoteToChat = { snippet ->
                            val id = checkNotNull(route.assistantId)
                            if (vm.quoteToChat(id, snippet)) openConversation(id) else returnToDraft(false)
                        },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Environments> {
                    val vm: EnvironmentsViewModel = metroViewModel()
                    val sshEnvs by vm.sshEnvironments.collectAsStateWithLifecycle()
                    EnvironmentsScreen(
                        fleet = fleet, onCreateHosted = createHosted,
                        onOpenProviders = { shell.navigate(Route.Presets) },
                        localAssistants = phoneAssistants,
                        assistance = assistance,
                        selectingBackendForCreation = installingForDraft,
                        sshEnvironments = sshEnvs,
                        dsh = DshWebEntry(stringResource(chooseDevice.label), chooseDevice.open),
                        onSaveSsh = vm::saveSsh,
                        onDeleteSsh = vm::deleteSsh,
                        onTestSsh = vm::testSsh,
                        onOpenTerminal = { owner, ssh -> shell.navigate(Route.Terminal(owner, ssh)) },
                        onOpenFiles = { owner, ssh -> shell.navigate(Route.Workspace(owner, ssh)) },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Terminal> { route ->
                    val vm: TerminalViewModel = metroViewModel()
                    val state by vm.state.collectAsStateWithLifecycle()
                    TerminalScreen(
                        state = state,
                        onConnect = { vm.connect(route.assistantId, route.sshId) },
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
                            onStartUpdate = checker::startInAppUpdate,
                            onInstallReady = { checker.installApk(context, it) },
                            onCancelDownload = checker::cancelDownload,
                        )
                    }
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
private fun LocalChatEntry(
    chat: LocalChat,
    state: com.henry.dalapp.feature.chat.ChatUiState,
    shell: ShellViewModel,
    onOpenDrawer: () -> Unit,
    onCreateAssistant: () -> Unit,
    onOpenConversation: (String) -> Unit,
) {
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
        communications = chat,
        state = state,
        onOpenDrawer = onOpenDrawer,
        onSend = chat::sendMessage,
        onStop = { state.runId?.let(chat::stopRun) },
        onSelectPreset = chat::selectPresetForCurrent,
        onSetReasoningLevel = chat::setReasoningLevel,
        onToggleApprovalMode = chat::toggleApprovalMode,
        onResolveApproval = { request, approved ->
            state.currentConversation?.let { chat.resolveApproval(it.id, request, approved) }
        },
        onCompactContext = chat::compactCurrentConversation,
        onChooseThreshold = chat::setCompactPercent,
        onChooseCompactionPreset = chat::setCompactionPreset,
        onRegenerateHere = chat::regenerateHere,
        speech = chat.speech,
        onOpenSpeech = { shell.navigate(Route.Speech) },
        onOpenSkills = { shell.navigate(Route.Skills) },
        readingPositions = chat.readingPositions,
        onResubmit = chat::resubmitQuestion,
        onOpenConversation = onOpenConversation,
        onCreateAssistant = onCreateAssistant,
        onTranslateMessage = chat::translateMessage,
        onDeleteMessage = chat::deleteMessage,
        onClearHistory = chat::clearPrivateHistory,
        onDismissError = chat::clearError,
        onConsumeDraftInsertion = chat::consumeDraftInsertion,
        onEditAssistant = { shell.navigate(Route.MemoryPersona) },
        onOpenAssistantMemory = { shell.navigate(Route.MemoryPersona) },
        onOpenAssistantTasks = { shell.navigate(Route.Tasks()) },
        onSearchAssistantMessages = { state.currentConversation?.let { shell.navigate(Route.Search(it.id)) } },
        onOpenWorkspace = { state.currentConversation?.takeIf { it.isAssistant }?.let { shell.navigate(Route.Workspace(it.id, null)) } },
        onOpenPresets = { shell.navigate(Route.Presets) },
        onFinishPicking = chat::finishPicking,
        onFinishVoice = chat::finishVoice,
        onRemoveAttachment = chat::removeComposerAttachment,
        onToggleSpeak = { chat.toggleSpeak(it, state.messages) },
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
