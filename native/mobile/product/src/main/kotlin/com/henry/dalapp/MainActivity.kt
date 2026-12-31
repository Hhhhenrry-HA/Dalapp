package com.henry.dalapp

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.henry.dalapp.agent.ProviderProfile
import com.henry.dalapp.feature.chat.*
import com.henry.dalapp.feature.providers.*
import com.henry.dalapp.mobile.*
import com.henry.dalapp.integration.*
import com.henry.dalapp.network.removeRetiredProfiles
import com.henry.dalapp.session.UiMessages
import com.henry.dalapp.storage.CompressionPreference
import com.henry.dalapp.ui.components.ChatAvatarCatalog
import com.henry.dalapp.ui.components.LocalChatAvatarCatalog
import com.henry.dalapp.ui.navigation.Route
import com.henry.dalapp.ui.screens.*
import com.henry.dalapp.feature.settings.SettingsScreen
import com.henry.dalapp.feature.settings.SpeechSettingsScreen
import com.henry.dalapp.speech.AudioPage
import com.henry.dalapp.speech.LocalAudio
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

class MainActivity : ComponentActivity() {
    private val app get() = application as DalappApplication
    private val incoming by viewModels<PhoneEntries>()

    private fun receive(value: android.content.Intent) {
        incoming.receive(this, value)
        setIntent(android.content.Intent(this, MainActivity::class.java))
    }

    override fun onStart() {
        super.onStart()
        app.tasks.foreground(this, true)
    }

    override fun onStop() {
        app.tasks.foreground(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        incoming.restore(this)
        if (savedInstanceState == null) receive(intent)
        else setIntent(android.content.Intent(this, MainActivity::class.java))
        setContent {
            val entry = incoming.head
            UpgradeGate(app) {
                UpdateNotice(app.updates)
                Dalapp(app.resident, entry = entry) { if (entry != null) incoming.finish(entry) }
            }
        }
    }
}

@Composable
internal fun Dalapp(resident: AndroidResident, task: JsonObject? = null, entry: PhoneEntry? = null,
                    opened: () -> Unit = {}) = PhoneTheme(resident) { display, changeDisplay ->
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val messages = remember { UiMessages() }
    val models = remember(resident) { AssistantModels(resident, messages) }
    val services = remember(models) { ProvidersViewModel(models, messages) }
    val changes by models.changes.collectAsStateWithLifecycle()
    val lists = rememberHomeLists()
    // Restore the SAF result owner before Android delivers an outstanding
    // backup URI. No conversation, credentials or intent is serialized.
    val stack = rememberSaveable(saver = Saver<SnapshotStateList<Route>, Boolean>(
        save = { if (it.lastOrNull() == Route.Backup) true else null },
        restore = { mutableStateListOf<Route>(Route.Me, Route.Settings, Route.Backup) },
    )) { mutableStateListOf<Route>(Route.Messages) }
    val route = stack.last()
    var directoryQuery by remember(stack.any { it is Route.Search }) { mutableStateOf("") }
    val network = remember(resident) { com.henry.dalapp.network.NetworkPageBinding(resident, context) }
    LaunchedEffect(route) { if (route == Route.Me || route == Route.Network) network.load() }
    val root = stack.size == 1
    val browserExit = remember(resident, route) { com.henry.dalapp.network.BrowserExit() }
    val back: () -> Unit = { browserExit.leave { if (stack.size > 1) stack.removeAt(stack.lastIndex) } }
    var rows by remember { mutableStateOf(emptyList<InboxRow>()) }
    var appearance by remember { mutableStateOf<PhoneAppearance?>(null) }
    var settings by remember { mutableStateOf<CompressionPreference?>(null) }
    var profiles by remember { mutableStateOf(emptyList<ProviderProfile>()) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var connecting by remember { mutableStateOf(true) }
    val retry = {
        refresh++
        Unit
    }
    fun warn(message: Int) {
        messages.toast(context.getString(message))
    }
    val submit: (suspend () -> Unit) -> Unit = { action ->
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn(e.chatIssue())
            }
        }
    }
    val mail = rememberFriendMail(resident, root, refresh)
    val actions = remember(resident, mail) { InboxActions(resident, submit, mail) }
    val inbox = remember(rows, failed, connecting, mail.rows, mail.failed) {
        Inbox(rows, actions, connecting, failed || mail.failed, retry, mail.rows)
    }
    LaunchedEffect(rows, changes, connecting, failed) {
        if (!connecting && !failed) context.syncShareTargets(resident, rows)
    }
    val names = remember(rows) { rows.associate { it.key to it.name } }
    val current = settings
    val drafts = remember(resident) { mutableMapOf<String, EditorDraft>() }
    fun navigate(next: Route) = browserExit.leave {
        when (next) {
            Route.Messages, Route.Me, Route.Contacts -> {
                stack.clear()
                stack.add(next)
            }

            is Route.Search -> if (next.id == null) stack.add(next) else stack.add(Route.Chat(next.id, search = true))

            is Route.Chat, is Route.Hosted, is Route.Group, is Route.Tasks, is Route.Contact, is Route.Persona, is Route.Presets, Route.CompactionSettings,
            Route.MyProfile, is Route.PrivateMemory, Route.SharedMemory, is Route.Skills, is Route.Workspace,
            Route.Network, Route.Settings, Route.About, Route.Appearance, Route.Diagnostics, Route.Speech, Route.DeliverResponse,
            Route.ImageGeneration, Route.WebSearch, Route.Mcp, Route.Environments, Route.Ssh, Route.Dsh, Route.Family,
            Route.BrowserSettings, Route.TaskAlerts, Route.System, Route.Backup -> stack.add(next)

            else -> warn(R.string.resident_not_open)
        }
    }
    suspend fun toDraft(owner: String, source: Route.Chat?, insert: suspend EditorDraft.() -> Unit) {
        val address = source?.thread?.address ?: owner
        drafts.getOrPut(address) { EditorDraft(address, resident, scope, owner) }.insert()
        if (stack.lastOrNull() != route) return
        back()
        if (source == null && (stack.lastOrNull() as? Route.Chat)?.id != owner) navigate(Route.Chat(owner))
    }
    fun open(key: String) {
        if (mail.rows.any { it.key == key }) return navigate(Route.Hosted(key))
        val row = rows.find { it.key == key } ?: return warn(R.string.inbox_search_missing)
        navigate(if (row.group) Route.Group(row.room) else Route.Chat(row.key))
    }
    var chooser by remember { mutableStateOf<PhoneEntry?>(null) }
    var capture by remember { mutableStateOf<PhoneEntry?>(null) }
    var initial by remember(task) { mutableStateOf(task?.let { PhoneEntry(task = it) }) }
    val request = entry ?: initial
    fun finish() {
        if (request === initial) initial = null else opened()
    }
    suspend fun enter(item: PhoneEntry, row: InboxRow, files: List<com.henry.dalapp.agent.MessageAttachment>) {
        val work = item.thread?.let { resident.chat.work(row.key, it, limit = 1).work }
        if (item.text.isNotEmpty() || files.isNotEmpty()) {
            val draft = drafts.getOrPut(row.key) { EditorDraft(row.key, resident, scope, row.key.takeUnless { row.group }) }
            draft.acceptShare(item.text, files)
        }
        chooser = null
        stack.clear()
        stack.add(Route.Messages)
        capture = item.takeIf { it.capture != null }
        stack.add(if (row.group) Route.Group(row.room) else Route.Chat(row.key, work))
        finish()
    }
    LaunchedEffect(request, connecting, failed, capture) {
        if (request == null || connecting || failed || capture != null) return@LaunchedEffect
        browserExit.leave(onCancel = ::finish) {
            when {
                request.dsh -> { stack.add(request.dshDevice?.let { Route.DshNotice(it) } ?: Route.Dsh); finish() }
                request.task != null -> { stack.add(Route.Tasks(link = request.task)); finish() }
                request.target == null -> chooser = request
                else -> submit {
                    try {
                        val destinations = resident.read { Json.decodeFromJsonElement<List<InboxRow>>(command("inbox")) }
                        val row = destinations.singleOrNull { it.key == request.target } ?: throw HomeFailure("missing")
                        enter(request, row, emptyList())
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { warn(R.string.task_notice_read_failed); finish() }
                }
            }
        }
    }
    LaunchedEffect(route, capture) {
        val target = capture?.target ?: return@LaunchedEffect
        val active = when (route) {
            is Route.Chat -> route.id == target && route.thread == null
            is Route.Group -> "group:${route.room}" == target
            else -> false
        }
        if (!active) capture = null
    }
    chooser?.let { pending ->
        key(pending) { ShareChooser(resident, pending, rows, { chooser = null; finish() }) { row, files ->
            enter(pending, row, files)
        } }
    }
    LaunchedEffect(resident) {
        try { resident.removeRetiredProfiles() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { warn(R.string.web_problem) }
    }
    LaunchedEffect(messages) {
        messages.events.collect { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    LaunchedEffect(resident, changes, refresh) {
        try { appearance = resident.appearance() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { warn(R.string.profile_appearance_failed) }
    }
    LaunchedEffect(resident, changes, refresh, route) {
        try {
            settings = resident.settings()
            if (route == Route.Me || route == Route.CompactionSettings) profiles = models.directory(null).first
            do {
                rows = resident.read { Json.decodeFromJsonElement<List<InboxRow>>(command("inbox")) }
                failed = false
                connecting = false
                if (root) delay(1400)
            } while (root)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            connecting = false
        }
    }
    BackHandler(!root, back)
    Surface(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalFriendMail provides mail,
            LocalChatAvatarCatalog provides (appearance?.catalog ?: ChatAvatarCatalog()),
            LocalPhonePending provides (request != null || chooser != null || capture != null),
            LocalCapture provides capture?.let { item -> CaptureRequest(item) { if (capture === item) capture = null } }) {
            key(route) { AudioPage(resident) { com.henry.dalapp.network.ChatBrowser(resident, route, names, browserExit) {
                when (route) {
                    Route.Messages, Route.Me, Route.Contacts -> HomeScreen(
                        route, lists, inbox, !connecting && !failed, false, retry,
                        ::navigate, ::open, { navigate(Route.Persona(null)) }, { navigate(Route.Group(null)) },
                        { navigate(Route.Dsh) }, actions::move,
                        current?.takeIf { route == Route.Me }?.let { compactionSettingsSummary(it, profiles) },
                        network,
                    )

                    is Route.Tasks -> TaskCenterScreen(resident, route.assistantId, route.link, names, back,
                        { navigate(Route.TaskAlerts) }) { navigate(Route.Chat(it)) }

                    is Route.Group -> GroupPage(resident, route.room, inbox, drafts, scope, back, ::warn, { navigate(Route.Speech) }, route.hit) { id ->
                        back()
                        navigate(Route.Group(id))
                    }

                    is Route.Hosted -> HostedConversation(mail, route.address, back)
                    is Route.Chat -> {
                        val chat = remember { LocalChat(route.id, route.thread, resident, models, scope) }
                        val editor = remember { drafts.getOrPut(chat.address) { EditorDraft(chat.address, resident, scope, route.id) } }
                        ChatScreen(
                            chat, names[route.id].orEmpty(), names, editor, { actions.viewed(route.id, it) },
                            back, { navigate(Route.Chat(it.owner, it)) }, { navigate(Route.Contact(route.id)) },
                            { navigate(Route.Presets(route.id)) }, { navigate(Route.CompactionSettings) },
                            { navigate(Route.Tasks(route.id)) }, { navigate(Route.Workspace(route.id, route)) },
                            { navigate(Route.Skills(route)) }, { navigate(Route.Speech) },
                            { work, hit -> navigate(Route.Chat(route.id, work, hit = hit)) }, route.search, route.hit
                        )
                    }

                    is Route.Presets -> {
                        val id = route.id
                        val state by remember(id) { services.uiState(id) }.collectAsStateWithLifecycle(ProvidersUiState())
                        PresetsScreen(
                            state.profiles,
                            state.activePresetId,
                            back,
                            id?.let { owner ->
                                { profile, model -> services.selectPreset(profile, model, owner, state.selectionRevision) }
                            },
                            services::saveProfile,
                            services::deleteProfile,
                            services::fetchModels,
                            models::suggest,
                            id
                        )
                    }

                    Route.CompactionSettings -> if (current != null) CompactionSettingsScreen(
                        current,
                        profiles,
                        { submit { resident.settings(current, current.copy(autoCompactPercent = it)) } },
                        { submit { resident.settings(current, current.copy(compactionPresetId = it)) } },
                        { navigate(Route.Presets(null)) },
                        back
                    )

                    is Route.Contact -> inbox.rows.find { it.key == route.id }?.let { row ->
                        var deleting by remember { mutableStateOf(false) }
                        ContactScreen(row, inbox, back, ::open, ::navigate, {
                            if (!deleting) {
                                deleting = true
                                submit {
                                    try {
                                        val refreshed = resident.change {
                                            val result = command("delete_contact") {
                                                put("target", target(row.key))
                                                put("name", row.name)
                                                put("history", row.history_epoch)
                                            }.jsonObject
                                            !result.flag("documents_revoked") || context.notifyWorkspaceRoots(revoked = true)
                                        }
                                        if (!refreshed) warn(R.string.workspace_roots_refresh_failed)
                                        drafts.values.removeAll { draft ->
                                            (draft.owner == row.key).also { if (it) draft.discard() }
                                        }
                                        if (stack.lastOrNull() == route) navigate(Route.Contacts)
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) {
                                        if (e.bindingCode() == "busy") warn(R.string.assistant_drawer_delete_busy)
                                        else throw e
                                    } finally { deleting = false }
                                }
                            }
                        }, !row.active && !deleting, onDeleteHistory = {
                            if (!deleting) {
                                deleting = true
                                submit {
                                    try {
                                        resident.deletePrivateHistory(row.key, row.history_epoch)
                                        warn(R.string.context_clear_done)
                                    } finally { deleting = false }
                                }
                            }
                        })
                    }

                    is Route.Persona -> if (route.id != null) ProfileEditor(resident, route.id, back, speech = { navigate(Route.Speech) }) { navigate(Route.ImageGeneration) } else NewFriend(models, back) { id ->
                        back()
                        navigate(Route.Chat(id))
                    }

                    is Route.Search -> DirectorySearch(inbox, resident, back, ::open, ::navigate, directoryQuery) { directoryQuery = it }

                    Route.MyProfile -> MyProfileScreen(resident, appearance, back)
                    is Route.PrivateMemory, Route.SharedMemory -> MemoryBrowserScreen(
                        resident, (route as? Route.PrivateMemory)?.id, back
                    ) { navigate(Route.Chat(it.owner, it.work, hit = it.position)) }
                    is Route.Skills -> SkillsScreen(resident, route.source, inbox.friends, { owner, prompt ->
                        toDraft(owner, route.source) { insertPrompt(prompt) }
                    }, back)
                    is Route.Workspace -> WorkspaceScreen(
                        resident, route.id, names[route.id].orEmpty(), back,
                        onQuote = { prompt -> toDraft(route.id, route.source) { insertPrompt(prompt) } },
                        onAttach = { uri -> toDraft(route.id, route.source) { attachWorkspace(context, uri) } },
                    )

                    Route.Network -> NetworkScreen(network, back)
                    Route.Diagnostics -> com.henry.dalapp.feature.settings.DiagnosticsPage(resident, models, back)
                    Route.Speech -> SpeechSettingsScreen(LocalAudio.current.binding, LocalAudio.current.player, back)
                    Route.DeliverResponse -> com.henry.dalapp.feature.settings.DeliveryPage(resident, back)
                    Route.Appearance -> if (display != null) SettingsScreen(display, changeDisplay, back)
                    Route.BrowserSettings -> com.henry.dalapp.network.BrowserSettingsScreen(resident, back, names)
                    Route.Environments -> DevicesScreen(resident, inbox, ::navigate, back)
                    Route.Ssh -> SshAccountsScreen(resident, inbox, back)
                    Route.Family -> FamilyScreen(resident, { navigate(Route.Ssh) }, back)
                    Route.Dsh -> DshDevices(resident, back)
                    is Route.DshNotice -> DshDevices(resident, back, route.deviceKey)
                    Route.WebSearch, Route.Mcp, Route.ImageGeneration -> ExternalToolScreen(resident, route, inbox, back)
                    Route.Settings -> SettingsHubScreen(resident, display?.themeMode?.labelZh, ::navigate, back)
                    Route.TaskAlerts -> AlertSettings(resident, back)
                    Route.System -> PhoneSettings(resident, rows, back) { navigate(Route.TaskAlerts) }
                    Route.Backup -> BackupScreen(resident, inbox, back)
                    Route.About -> AboutScreen(back)

                    else -> error("unregistered destination")
                }
            } } }
        }
    }
}
