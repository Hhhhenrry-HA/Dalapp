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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.unit.dp
import com.henry.dalapp.feature.chat.ChatRemovalHost
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.henry.dalapp.agent.groupConversation
import com.henry.dalapp.feature.chat.SystemDestination
import com.henry.dalapp.host.HostedId
import com.henry.dalapp.ui.components.*
import com.henry.dalapp.ui.screens.*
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
import com.henry.dalapp.feature.environment.PhoneHomeViewModel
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
import com.henry.dalapp.feature.settings.DiagnosticsScreen
import com.henry.dalapp.feature.environment.EnvironmentsScreen
import com.henry.dalapp.feature.environment.DshWebEntry
import com.henry.dalapp.feature.extensions.McpServersScreen
import com.henry.dalapp.session.resolvePreset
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
    internal val notificationTarget get() = entries.notifications.active
    internal val pendingLinks get() = entries.notifications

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

    private fun receiveEntry(intent: Intent) {
        entries.receive(this, intent)
        taskNotifications.target(intent)?.let(pendingLinks::post)
        if (intent.opensDevices()) pendingLinks.requestDevices()
        if (entries.activeEntryId != null) {
            pendingLinks.active?.let(pendingLinks::defer)
            pendingLinks.deferDevices()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receiveEntry(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.henry.dalapp.feature.chat.browser.initializeAssistantBrowser(applicationContext)
        entries.restore(this)
        if (savedInstanceState == null) receiveEntry(intent)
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
                val navigation = shell.navigator
                val origin = navigation.current
                val chatRoute = origin as? Route.Chat
                val confirm = com.henry.dalapp.feature.chat.browser.rememberBrowserChatExit(
                    phoneAssistantId = chatRoute?.takeIf { it.destination == SystemDestination.PHONE }?.key,
                    groupId = chatRoute?.takeIf { it.destination == SystemDestination.GROUP }?.key?.substringAfter(':'),
                )
                val leave: com.henry.dalapp.feature.chat.browser.ChatExitRequest = { cancel, action ->
                    if (navigation.current != origin) cancel() else confirm(cancel) {
                        if (navigation.current == origin) action() else cancel()
                    }
                }
                val mainLists = rememberHomeLists()
                val chatViewModel: ChatViewModel = metroViewModel()
                com.henry.dalapp.feature.chat.ComposerCaptureHost(chatViewModel.chat) { captured, acknowledge ->
                    DeviceHost(beforeLeave = leave, incoming = entries.activeEntryId ?: captured?.id, onRemoteOpened = {
                        // 只在真正切到远程后退出设备管理页，取消登录或设备选择时仍回到原处。
                        if (shell.navigator.current == Route.Environments) shell.navigateBack()
                    }) { chooseDevice ->
                        Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                            AppContent(chooseDevice, shell, state, chatViewModel, mainLists, leave, captured, acknowledge)
                            ChatRemovalHost(chatViewModel.chat.removals)
                            ForegroundUpdates(shell.updateChecker, androidx.compose.ui.Modifier.align(androidx.compose.ui.Alignment.TopCenter))
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AppContent(chooseDevice: DshEntry, shell: ShellViewModel, shellState: ShellUiState,
        chatViewModel: ChatViewModel, mainLists: HomeLists, guard: com.henry.dalapp.feature.chat.browser.ChatExitRequest,
        captured: com.henry.dalapp.feature.chat.SystemDraft?, acknowledge: (String) -> Unit) {
        fun leave(action: () -> Unit) = guard({}, action)
        val chat = chatViewModel.chat
        val fleet = chat.fleet
        val compactionProfiles by fleet.profiles.collectAsStateWithLifecycle()
        val devices by fleet.devices.collectAsStateWithLifecycle()
        val storageIssue by fleet.storageFailed.collectAsStateWithLifecycle()
        val nav = shell.navigator
        val currentChat = nav.current as? Route.Chat
        val inLocalChat = currentChat?.destination == SystemDestination.PHONE
        val activeGroupId = currentChat?.takeIf { it.destination == SystemDestination.GROUP }?.key?.substringAfter(':')
        val repo = (application as DalappApplication).graph.storage
        var createGroup by rememberSaveable { mutableStateOf(false) }
        val groups = chat.groups
        val groupRoster by groups.roster.collectAsStateWithLifecycle()
        val groupThreads = groupRoster.orEmpty()
        val groupActivity by groups.activity.collectAsStateWithLifecycle()
        var initialHost by rememberSaveable { mutableStateOf<String?>(null) }
        val back: () -> Unit = { leave(shell::navigateBack) }
        val navigate: (Route) -> Unit = { target -> leave { shell.navigate(target) } }
        LaunchedEffect(storageIssue) { if (storageIssue) chat.showToast(getString(R.string.host_storage_issue)) }
        LaunchedEffect(fleet) {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                fleet.observeForeground()
            }
        }
        val chatState by chat.uiState.collectAsStateWithLifecycle()
        val pairingReady by fleet.storageReady.collectAsStateWithLifecycle()
        val paired = devices.values.filter { it.paired && it.serverId.isNotBlank() }
        val preserveServers = paired.filterNot { it.hasCurrentRoster }.mapTo(mutableSetOf()) { it.serverId }
        val hostedSidebarIds = paired.flatMap { host -> host.assistants.map { HostedId(host.serverId, it.id) } }
        val localSidebarIds = shellState.conversations.map { it.id }.toSet()
        LaunchedEffect(pairingReady, storageIssue, chatState.ready, localSidebarIds, hostedSidebarIds, preserveServers) {
            if (pairingReady && !storageIssue && chatState.ready && !fleet.storageFailed.value && devices == fleet.devices.value) {
                try { repo.reconcileAssistantSidebar(hostedSidebarIds, preserveServers) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { chat.showToast(getString(R.string.drawer_assistant_order_failed)) }
            }
        }
        val systemDrafts by chat.systemDrafts.collectAsStateWithLifecycle()
        val creation by chatViewModel.creation.collectAsStateWithLifecycle()
        var createDialog by rememberSaveable { mutableStateOf(false) }
        var installingForDraft by rememberSaveable { mutableStateOf(false) }
        val phoneAssistants = remember(shellState.conversations) {
            systemTargets(shellState.conversations, emptyList(), emptyList()).associate { it.id to it.displayName }
        }
        val phoneLabel = stringResource(R.string.host_phone)
        val availableGroupMembers = androidx.compose.runtime.remember(shellState.conversations, devices, phoneLabel, chatState.ready) {
            groupCandidates(shellState.conversations, devices.values, phoneLabel, chatState.ready)
        }
        val toast by shell.toast.collectAsStateWithLifecycle()
        val updateCheckState by shell.updateChecker.checkState.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        fun showChat(key: String, hit: com.henry.dalapp.storage.MessageSearchHit? = null) {
            if (SystemDestination.of(key) == SystemDestination.PHONE) chat.selectConversation(key)
            nav.openChat(key, hit?.messageId)
        }
        val openConversation: (String) -> Unit = { key ->
            if (currentChat?.key != key) leave { showChat(key) }
        }
        suspend fun openLocalRecord(id: String, notice: TaskNotificationTarget.Local? = null): Boolean {
            val latest = nav.beginLookup()
            val current = { latest() && (notice == null || (notificationTarget == notice && entries.activeEntryId == null)) }
            val result = try {
                if (SystemDestination.of(id) == SystemDestination.GROUP) {
                    val groupId = groups.groupForNotification(id)
                    when {
                        !current() -> LocalChat.RecordOpen.SUPERSEDED
                        groupId == null -> LocalChat.RecordOpen.MISSING
                        else -> {
                            nav.openChat(groupConversation(groupId))
                            LocalChat.RecordOpen.OPENED
                        }
                    }
                } else chat.openRecord(id, current, onChat = { nav.openChat(id) },
                    onJournal = { shell.navigate(Route.TaskJournal(it)) })
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) {
                if (current()) chat.showToast(getString(R.string.task_notice_read_failed))
                LocalChat.RecordOpen.SUPERSEDED
            }
            if (notice != null) when (result) {
                LocalChat.RecordOpen.SUPERSEDED -> pendingLinks.defer(notice)
                LocalChat.RecordOpen.OPENED, LocalChat.RecordOpen.MISSING -> pendingLinks.consume(notice)
            }
            return result != LocalChat.RecordOpen.MISSING
        }
        val localTarget = (notificationTarget as? TaskNotificationTarget.Local)?.takeIf { entries.activeEntryId == null && captured == null }
        LaunchedEffect(localTarget, chatState.ready) {
            if (localTarget == null || !chatState.ready) return@LaunchedEffect
            fun consume() = pendingLinks.consume(localTarget)
            fun follow() {
                if (notificationTarget != localTarget || entries.activeEntryId != null) return
                val run = localTarget.taskRunId
                if (run != null) {
                    nav.openTaskRun(run)
                    consume()
                } else scope.launch {
                    if (!openLocalRecord(localTarget.sessionId, localTarget)) chat.showToast(getString(R.string.assistant_recipient_missing))
                }
            }
            if (localTarget.taskRunId == null && localTarget.sessionId == currentChat?.key) consume()
            else guard({ pendingLinks.defer(localTarget) }, ::follow)
        }

        LaunchedEffect(toast) {
            toast?.let { msg ->
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                shell.clearToast()
            }
        }

        val targets = remember(shellState.conversations, devices, groupThreads) {
            systemTargets(shellState.conversations, devices.values, groupThreads)
        }
        val groupUnavailable by groups.rosterFailed.collectAsStateWithLifecycle()
        val captureReady = chatState.ready && when (captured?.target?.let(SystemDestination.Companion::of)) {
            SystemDestination.PHONE -> shellState.rosterLoaded
            SystemDestination.GROUP -> groupRoster != null || groupUnavailable
            SystemDestination.HOST -> pairingReady || storageIssue
            null -> false
        }
        val captureTarget = targets.singleOrNull { it.id == captured?.target }
        var retryCapture by remember(captured?.id) { mutableStateOf(0) }
        var captureFailed by remember(captured?.id) { mutableStateOf(false) }
        LaunchedEffect(captured?.id, captureReady, captureTarget, retryCapture, systemDrafts, nav.current, entries.activeEntryId) {
            val draft = captured ?: return@LaunchedEffect
            if (!captureReady) return@LaunchedEffect
            val owner = draft.target
            if (captureTarget == null || !chat.offerSystemDraft(draft)) {
                captureFailed = true
                return@LaunchedEffect
            }
            // Transfer the launcher slot to the saved FIFO. Only the matching editor acknowledges
            // the queue head, after its draft transaction, or on an explicit cancellation.
            acknowledge(draft.id)
            if (nav.current == Route.Messages && entries.activeEntryId == null) showChat(owner)
            else if (currentChat?.key != owner) chat.showToast(getString(R.string.entry_waiting))
        }
        val completeRoster = chatState.ready && groupRoster != null && shellState.rosterLoaded && pairingReady &&
            !storageIssue && devices == fleet.devices.value && !fleet.storageFailed.value
        SystemShortcuts(targets, snapshotComplete = completeRoster, preserveServers = preserveServers)
        LaunchedEffect(nav.current) {
            if (nav.current != Route.Backup && nav.current != Route.Skills) entries.leaveImport()
        }
        fun handoff(target: String?, cancel: () -> Unit = {}, commit: () -> Unit) {
            if (target != null && currentChat?.key == target && nav.current == currentChat) commit() else guard(cancel, commit)
        }
        entries.Present(targets, chatState.ready, chat, beforeLeave = ::handoff,
            onSkill = { shell.navigate(Route.Skills) }, onBackup = { shell.navigate(Route.Backup) },
            onDevice = { shell.navigate(Route.Environments) }) { target ->
            createDialog = false
            createGroup = false
            if (currentChat?.key != target.id) showChat(target.id)
        }
        val replyTargets by taskNotifications.replyDraftTargets.collectAsStateWithLifecycle()
        val editor = chatState.media.draft
        LaunchedEffect(replyTargets, currentChat, chatState.ready, editor.owner, editor.saving, systemDrafts) {
            val owner = editor.owner ?: return@LaunchedEffect
            if (inLocalChat && currentChat?.key == owner && chatState.ready && !editor.saving && owner in replyTargets && chat.isSelected(owner)) {
                taskNotifications.takeReplyDraft(owner) { text ->
                    chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(owner, text)).also { accepted ->
                        if (accepted) chat.showToast(getString(R.string.entry_reply_recovered))
                    }
                }
            }
        }
        fun insertDraft(assistant: String, text: String, accepted: () -> Unit = {}) {
            handoff(assistant) {
                if (chat.offerSystemDraft(com.henry.dalapp.feature.chat.SystemDraft(assistant, text))) {
                    accepted()
                    if (currentChat?.key != assistant) showChat(assistant)
                } else chat.showToast(context.getString(R.string.assistant_draft_needs_owner))
            }
        }
        val assistance = com.henry.dalapp.feature.environment.HostSetupAssistance(
            phoneAssistants = phoneAssistants, askInChat = ::insertDraft, repo = repo,
        )

        val openRecordedConversation: suspend (String) -> Boolean = { id ->
            if (HostedId.parse(id) != null) {
                val exists = targets.any { it.id == id }
                if (exists) openConversation(id)
                exists
            } else openLocalRecord(id)
        }
        LaunchedEffect(creation) {
            if (creation == ChatViewModel.Creation.COMPLETE) {
                createDialog = false
                navigate(Route.Contact(checkNotNull(chatViewModel.createdId)))
                chatViewModel.clearCreation()
            }
        }
        LaunchedEffect(nav.current) {
            if (Route.Environments !in nav.backStack) installingForDraft = false
        }
        if (createDialog) CreateAssistantDialog(
            submission = creation, fleet = fleet, initialHost = initialHost,
            onHosted = { createDialog = false; navigate(Route.Contact(it)) },
            onDismiss = { createDialog = false; chatViewModel.clearCreation() },
            onCreate = chatViewModel::createAssistant,
            visible = !installingForDraft,
            onInstallBackend = { installingForDraft = true; navigate(Route.Environments) },
        )
        val openCreate: () -> Unit = { initialHost = null; createDialog = true }
        if (createGroup) com.henry.dalapp.feature.chat.GroupProfileDialog(
            candidates = availableGroupMembers, initial = null, onClose = { createGroup = false },
            onSave = { profile -> groups.create(profile) { id ->
                createGroup = false
                openConversation(groupConversation(id))
            } },
        )
        val createHosted: (String) -> Unit = {
            initialHost = it
            if (installingForDraft) {
                if (nav.current == Route.Environments) shell.navigateBack()
                installingForDraft = false
            }
            createDialog = true
        }
        val setup by chat.setupRequest.collectAsStateWithLifecycle()
        val savedDevices by fleet.servers.collectAsStateWithLifecycle()
        val setupWindow = when {
            currentChat == null || createDialog || createGroup -> null
            activeGroupId != null -> currentChat.key.takeIf { groupThreads.any { it.id == activeGroupId } }
            inLocalChat -> currentChat.key.takeIf { chatState.ready && chat.isSelected(it) && chatState.currentConversation?.id == it }
            else -> null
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
                    onOpenProviders = { clear(); navigate(Route.Presets()) },
                    assistance = assistance,
                    onEditConnection = { clear(); navigate(Route.Environments) },
                    onChooseAnotherServer = { clear(); navigate(Route.Environments) },
                ) else androidx.compose.material3.AlertDialog(
                    onDismissRequest = { clear() }, title = { androidx.compose.material3.Text(stringResource(com.henry.dalapp.feature.environment.R.string.host_setup)) },
                    text = { androidx.compose.material3.Text(stringResource(R.string.host_setup_select)) },
                    confirmButton = { androidx.compose.material3.TextButton(onClick = { clear(); navigate(Route.Environments) }) {
                        androidx.compose.material3.Text(stringResource(R.string.host_choose_device))
                    } },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { clear() }) {
                        androidx.compose.material3.Text(stringResource(R.string.drawer_cancel))
                    } },
                )
            }
        }
        val openRecipient: (String) -> Unit = { id ->
            if (id != currentChat?.key) leave {
                scope.launch {
                    val opened = if (HostedId.parse(id) != null) {
                        targets.any { it.id == id }.also { if (it) showChat(id) }
                    } else openLocalRecord(id)
                    if (!opened) chat.showToast(context.getString(R.string.assistant_recipient_missing))
                }
            }
        }

        val restored by chat.restored.collectAsStateWithLifecycle()
        val inbox = rememberInbox(repo, chat, targets, devices.values, groupThreads, groupActivity,
            chatState.activities, shellState, completeRoster, shell.readReports)
        val home: @Composable (Route) -> Unit = { page ->
            val summary = if (page == Route.Me) com.henry.dalapp.feature.chat.compactionSettingsSummary(
                shellState.settings, compactionProfiles,
            ) else null
            HomeScreen(page, mainLists, inbox, chatState.ready, restored == false, chat::restoreEditors,
                compactionSummary = summary,
                onNavigate = shell::navigate, onOpen = openConversation, onAdd = openCreate,
                onGroup = { createGroup = true }, onDsh = chooseDevice.open,
                onOpenJournal = { shell.navigate(Route.TaskJournal(it)) },
                onTask = nav::openTaskRun,
                onMove = { id, upward ->
                    scope.launch {
                        try { repo.moveAssistantInSidebar(id, upward, inbox.friends.map { it.key }) }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (_: Exception) { chat.showToast(getString(R.string.drawer_assistant_order_failed)) }
                    }
                },
            )
        }
        androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
            if (captured != null && captureFailed && entries.activeEntryId == null) {
                androidx.compose.material3.Snackbar(modifier = Modifier.statusBarsPadding(),
                    action = { androidx.compose.material3.TextButton(onClick = {
                        groups.retryRoster(); retryCapture++
                    }) { androidx.compose.material3.Text(stringResource(R.string.integration_capture_retry),
                        color = androidx.compose.material3.MaterialTheme.colorScheme.inversePrimary) } },
                    dismissAction = { androidx.compose.material3.TextButton(onClick = { acknowledge(captured.id) }) {
                        androidx.compose.material3.Text(stringResource(R.string.integration_capture_discard),
                            color = androidx.compose.material3.MaterialTheme.colorScheme.inverseOnSurface)
                    } }, actionOnNewLine = true,
                ) { androidx.compose.material3.Text(stringResource(R.string.integration_capture_pending)) }
            }
            CompositionLocalProvider(LocalChatAvatarCatalog provides inbox.avatars) {
        NavDisplay(
            backStack = nav.backStack,
            onBack = back,
            entryProvider = entryProvider {
                entry<Route.Messages> { home(it) }
                entry<Route.Contacts> { home(it) }
                entry<Route.Me> { home(it) }
                entry<Route.Chat> { route ->
                    val id = route.key
                    val target = HostedId.parse(id)
                    val device = devices.values.singleOrNull { it.paired && it.serverId == target?.server }
                    val group = if (route.destination == SystemDestination.GROUP)
                        groupThreads.firstOrNull { groupConversation(it.id) == id } else null
                    val visible = nav.current == route
                    val row = inbox.byKey[id]
                    val elsewhere = inbox.unread - (row?.badge ?: 0)
                    val location = nav.location?.takeIf { it.first == id }?.second
                    val located = { nav.located(id, location) }
                    val profile = { navigate(Route.Contact(id)) }
                    val removed = { chat.discardPendingDrafts(id); nav.removed(id) }
                    val readThrough = rememberReadThrough(id, row, inbox, visible && notificationTarget == null && captured == null &&
                        entries.activeEntryId == null && !createDialog && !createGroup && setup == null &&
                        androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused)
                    val restoreDraft = systemDrafts[id]
                    val consumed: (String) -> Unit = { chat.consumeSystemDraft(id, it) }
                    val localReady = chatState.ready && chatState.currentConversation?.id == id && chat.isSelected(id)
                    val missing = when (route.destination) {
                        SystemDestination.GROUP -> groupRoster != null && group == null
                        SystemDestination.HOST -> pairingReady && !storageIssue && device == null
                        SystemDestination.PHONE -> shellState.rosterLoaded && id !in phoneAssistants
                    }
                    if (missing || (target != null && device == null && storageIssue)) {
                        MissingChat(onBack = back)
                    } else com.henry.dalapp.feature.chat.ChatMediaHost(chat.speech, active = visible) {
                        when {
                            group != null -> com.henry.dalapp.feature.chat.GroupChatScreen(
                                thread = group, activity = groupActivity[group.id], candidates = availableGroupMembers,
                                systemDraft = restoreDraft, onSystemDraftConsumed = consumed,
                                groups = groups, speech = chat.speech, onSpeech = { navigate(Route.Speech) },
                                portraitRepository = repo, portraitFleet = fleet,
                                onBack = back, onDeleted = removed,
                                preferences = { inbox.byKey[id]?.let { GroupPreferences(it, inbox) } },
                                unreadElsewhere = elsewhere, onReadThrough = readThrough,
                                initialMessageId = location, onInitialMessageConsumed = located,
                            )
                            target != null && device != null -> com.henry.dalapp.feature.chat.HostedChatScreen(
                                fleet = fleet, sshId = device.sshId, target = target,
                                systemDraft = restoreDraft, onSystemDraftConsumed = consumed,
                                onBack = back, onOpenProviders = { navigate(Route.Presets()) }, onDeleted = removed,
                                compactionSettings = shellState.settings,
                                onOpenCompactionSettings = { navigate(Route.CompactionSettings) },
                                onOpenRecipient = openRecipient, speech = chat.speech,
                                onWorkspace = { navigate(Route.HostedWorkspace(device.sshId, target.server, target.assistant)) },
                                onSearch = { navigate(Route.Search(id)) },
                                onSkills = { navigate(Route.HostedSkills(id)) }, onSpeech = { navigate(Route.Speech) },
                                unreadElsewhere = elsewhere, onReadThrough = readThrough, onProfile = profile,
                                initialMessageId = location, onInitialMessageConsumed = located,
                                taskReceipt = row?.hostedReceipt(),
                            )
                            route.destination == SystemDestination.PHONE && localReady -> {
                                LifecycleResumeEffect(id, visible, notificationTarget) {
                                    if (nav.current == route && notificationTarget == null && chat.isSelected(id)) taskNotifications.chatOpened(id)
                                    onPauseOrDispose { }
                                }
                                LocalChatEntry(chat, chatState, navigate, back, openCreate, openRecipient,
                                    portraitRepository = repo,
                                    unreadElsewhere = elsewhere, onReadThrough = readThrough, onProfile = profile,
                                    initialMessageId = location, onInitialMessageConsumed = located,
                                    taskReceipt = row?.localReceipt { run -> leave { nav.openTaskRun(run) } })
                            }
                            else -> LoadingChat(restored == false, chat::restoreEditors, back)
                        }
                    }
                }

                entry<Route.Search> { route ->
                    InboxSearch(route.ownerId, targets, groupThreads, chat, openConversation,
                        onHit = { hit -> showChat(hit.conversationId, hit) }, onBack = shell::navigateBack)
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
                        LocalChatEntry(chat, state, navigate, back, openCreate, openRecipient)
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
                    val models = remember(chatState.providerProfiles) { chatState.providerProfiles.flatMap { it.toPresets() } }
                    val assistant = shellState.conversations.firstOrNull { it.isAssistant && it.id == taskRoute.assistantId }
                    TaskCenterScreen(
                        controller = graph.taskController,
                        models = models,
                        workspaces = workspaces,
                        currentModelId = if (taskRoute.assistantId == null) shellState.defaultPreset?.id
                            else assistant?.resolvePreset(models, shellState.settings.defaultPresetId)?.id,
                        currentApproval = assistant?.approvalMode ?: com.henry.dalapp.agent.ApprovalMode.ASK,
                        currentAssistantId = assistant?.id,
                        assistantNames = phoneAssistants,
                        assistantModes = shellState.conversations.filter { it.isAssistant }.associate { it.id to it.approvalMode },
                        runningChats = chatState.activities.entries.filterNot { it.value.scheduled || com.henry.dalapp.host.HostedId.parse(it.key) != null }.map { (id, activity) ->
                            RunningTaskChat(id, phoneAssistants[id]?.takeIf(String::isNotBlank), activity)
                        } + devices.values.filter { it.hasCurrentRoster }.flatMap { host -> host.assistants.mapNotNull { assistant ->
                            // Group runs, including their stop and approval commands, belong to GroupChat.
                            val run = assistant.active?.takeIf { it.groupId.isEmpty() } ?: return@mapNotNull null
                            val id = com.henry.dalapp.host.HostedId(host.serverId, assistant.id).key
                            RunningTaskChat(id, inbox.avatars.titles[id],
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
                            val runId = token.substringAfter('/')
                            val target = devices.values.singleOrNull { it.serverId == id?.server && it.hasCurrentRoster }
                            val active = target?.assistants?.singleOrNull { it.id == id?.assistant }?.active
                            if (id == null) chat.stopRun(token)
                            else if (target == null || active == null || active.id != runId || active.groupId.isNotEmpty()) false else {
                                scope.launch {
                                    try {
                                        fleet.request(target.sshId, com.henry.dalapp.host.HostRequest("stop", id.server,
                                            assistantId = id.assistant, runId = runId))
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

                entry<Route.Presets> { route ->
                    val vm: ProvidersViewModel = metroViewModel()
                    val state by remember(vm, route.ownerId) { vm.uiState(route.ownerId) }
                        .collectAsStateWithLifecycle(initialValue = com.henry.dalapp.feature.providers.ProvidersUiState())
                    PresetsScreen(
                        fleet = fleet, ownerId = route.ownerId,
                        profiles = state.profiles,
                        activePresetId = state.activePresetId,
                        onBack = shell::navigateBack,
                        onSelectPreset = { preset ->
                            vm.selectPreset(preset, route.ownerId)
                            if (nav.current == route) shell.navigateBack()
                        },
                        onSaveProfile = { profile, chosen -> vm.saveProfile(profile, chosen, route.ownerId) },
                        onDeleteProfile = vm::deleteProfile,
                        onFetchModels = vm::fetchModels,
                    )
                }
                entry<Route.Contact> { route ->
                    val row = inbox.byKey[route.key]
                    if (row == null || row.group) MissingChat(shell::navigateBack) else ContactScreen(
                        row, inbox, shell::navigateBack, openConversation, shell::navigate,
                        onDelete = { chat.deleteConversation(route.key) { nav.removed(route.key) } },
                        canDelete = chatState.ready && route.key !in chatState.activities &&
                            chatState.activities.values.none { it.issuerId == route.key },
                    )
                }
                entry<Route.MyProfile> {
                    val vm: MemoryViewModel = metroViewModel()
                    com.henry.dalapp.feature.memory.MyProfileScreen(vm, shell::navigateBack) { MyAvatarEditor(inbox) }
                }
                entry<Route.SharedMemory> {
                    val vm: MemoryViewModel = metroViewModel()
                    com.henry.dalapp.feature.memory.SharedMemoryScreen(vm, shell::navigateBack)
                }
                entry<Route.Persona> { route ->
                    val memory: MemoryViewModel = metroViewModel()
                    val settings: AppSettingsViewModel = metroViewModel()
                    val imageSetup: ImageGenSetupViewModel = metroViewModel()
                    FriendPersonaRoute(route.key, memory, settings, imageSetup, chat.speech, fleet,
                        inbox.presentation.avatars[route.key], inbox.byKey[route.key]?.target?.device, shell::navigateBack)
                }
                entry<Route.PrivateMemory> { route ->
                    val vm: MemoryViewModel = metroViewModel()
                    val hosted = HostedId.parse(route.key)
                    com.henry.dalapp.feature.memory.PrivateMemoryScreen(vm, hosted?.assistant ?: route.key, shell::navigateBack, hosted, fleet)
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
                    val source = (nav.backStack.dropLast(1).lastOrNull() as? Route.Chat)
                        ?.takeIf { it.destination == SystemDestination.PHONE }?.key
                    var choosing by remember { mutableStateOf(false) }
                    fun prepare(id: String) {
                        choosing = false
                        insertDraft(id, vm.generationDraft)
                    }
                    if (choosing) ChooseAssistant(inbox.friends.filter { it.target.phone }, ::prepare) { choosing = false }
                    SkillsScreen(
                        incoming = entries.skillImport, consumed = { request?.let { entries.finish(it.id) } }, skills = state.skills,
                        activeSkillIds = if (source == null) emptySet() else state.activeSkillIds,
                        isMutating = state.isMutating,
                        onSaveSkill = vm::save,
                        onToggleSkill = vm::toggleEnabled,
                        onDeleteSkill = vm::delete,
                        onGenerate = { if (source != null) prepare(source) else choosing = true },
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
                            insertDraft(id, snippet)
                        },
                        onBack = shell::navigateBack,
                    )
                }

                entry<Route.Family> {
                    val access = (application as DalappApplication).graph.family
                    com.henry.dalapp.feature.environment.FamilyScreen(access, { client, assistant ->
                        navigate(Route.FamilyChat(client, assistant))
                    }, back)
                }
                entry<Route.FamilyChat> { route ->
                    val access = (application as DalappApplication).graph.family
                    val directory by access.state.collectAsStateWithLifecycle()
                    val device = directory.devices.singleOrNull { it.clientId == route.clientId }
                    if (device == null) MissingChat(onBack = back)
                    else if (com.henry.dalapp.feature.environment.deviceNetworkReady(device.endpoint.address,
                        visible = nav.current == route, lanDevice = device.endpoint.sshUser == null, onCancel = back)) {
                        com.henry.dalapp.feature.chat.FamilyChatScreen(access, device, route.assistantId, nav.current == route, back)
                    }
                }
                entry<Route.Environments> {
                    val vm: EnvironmentsViewModel = metroViewModel()
                    val phoneHome: PhoneHomeViewModel = metroViewModel()
                    val sshEnvs by vm.sshEnvironments.collectAsStateWithLifecycle()
                    EnvironmentsScreen(
                        fleet = fleet, onCreateHosted = createHosted,
                        phoneHome = phoneHome,
                        onOpenProviders = { navigate(Route.Presets()) },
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

                entry<Route.Network> { NetworkScreen(onBack = shell::navigateBack) }
                entry<Route.Settings> { SettingsHubScreen(shellState, shell::navigate, shell::navigateBack) }
                entry<Route.CompactionSettings> {
                    com.henry.dalapp.feature.chat.CompactionSettingsScreen(
                        settings = shellState.settings,
                        profiles = compactionProfiles,
                        devices = devices.values,
                        onManageDevices = { navigate(Route.Environments) },
                        onChooseThreshold = chat::setCompactPercent,
                        onChooseModel = chat::setCompactionPreset,
                        onManageModels = { navigate(Route.Presets()) },
                        onBack = shell::navigateBack,
                    )
                }
                entry<Route.About> {
                    val checker = shell.updateChecker
                    val installState by checker.installState.collectAsStateWithLifecycle()
                    AboutScreen(shell::navigateBack) {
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
    }
}

/** 本机私聊与只读任务日志共用呈现；只有前者带联系人动作。 */
@Composable
private fun LocalChatEntry(
    chat: LocalChat,
    state: com.henry.dalapp.feature.chat.ChatUiState,
    navigate: (Route) -> Unit,
    onBack: () -> Unit,
    onCreateAssistant: () -> Unit,
    onOpenConversation: (String) -> Unit,
    unreadElsewhere: Int = 0,
    onReadThrough: (String) -> Unit = {},
    onProfile: (() -> Unit)? = null,
    initialMessageId: String? = null,
    onInitialMessageConsumed: () -> Unit = {},
    taskReceipt: (@Composable () -> Unit)? = null,
    portraitRepository: com.henry.dalapp.storage.DalappRepository? = null,
) {
    if (!state.ready) {
        LoadingChat(false, chat::restoreEditors, onBack)
        return
    }
    val owner = state.currentConversation?.takeIf { it.isAssistant }?.id
    ChatScreen(
        communications = chat,
        state = state,
        onBack = onBack,
        onProfile = onProfile, onReadThrough = onReadThrough, unreadElsewhere = unreadElsewhere,
        taskReceipt = taskReceipt,
        portraitRepository = portraitRepository,
        onSend = chat::sendMessage,
        onStop = { state.runId?.let(chat::stopRun) },
        onSelectPreset = chat::selectPresetForCurrent,
        onSetReasoningLevel = chat::setReasoningLevel,
        onSetApprovalMode = chat::setApprovalMode,
        onResolveApproval = { request, approved, note ->
            state.currentConversation?.let { chat.resolveApproval(it.id, request, approved, note) }
        },
        onCompactContext = chat::compactCurrentConversation,
        onOpenCompactionSettings = { navigate(Route.CompactionSettings) },
        onRepeat = chat::repeatReply,
        speech = chat.speech,
        onOpenSpeech = { navigate(Route.Speech) },
        onOpenSkills = { navigate(Route.Skills) },
        readingPositions = chat.readingPositions,
        onOpenConversation = onOpenConversation,
        onCreateAssistant = onCreateAssistant,
        onTranslateMessage = chat::translateMessage,
        onDeleteMessage = chat::deleteMessage,
        onClearHistory = chat::clearPrivateHistory,
        onDismissError = chat::clearError,
        onOpenAssistantTasks = { navigate(Route.Tasks(assistantId = owner)) },
        onSearchAssistantMessages = { owner?.let { navigate(Route.Search(it)) } },
        onOpenWorkspace = { owner?.let { navigate(Route.Workspace(it, null)) } },
        onOpenPresets = { navigate(Route.Presets(owner)) },
        onFinishVoice = chat::finishVoice,
        onRemoveAttachment = chat::removeComposerAttachment,
        initialMessageId = initialMessageId, onInitialMessageConsumed = onInitialMessageConsumed,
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
