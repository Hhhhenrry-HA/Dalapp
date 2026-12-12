package com.henry.dalapp

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import com.henry.dalapp.ui.navigation.Route
import com.henry.dalapp.ui.DalappViewModel
import com.henry.dalapp.ui.screens.BackupScreen
import com.henry.dalapp.ui.screens.CapabilitiesScreen
import com.henry.dalapp.ui.screens.MessageSearchScreen
import com.henry.dalapp.ui.screens.ChatScreen
import com.henry.dalapp.ui.screens.DalappDrawerContent
import com.henry.dalapp.ui.screens.DiagnosticsScreen
import com.henry.dalapp.ui.screens.EnvironmentsScreen
import com.henry.dalapp.ui.screens.McpServersScreen
import com.henry.dalapp.ui.screens.MemoryAndPersonaScreen
import com.henry.dalapp.ui.screens.PresetsScreen
import com.henry.dalapp.ui.screens.SettingsHubScreen
import com.henry.dalapp.ui.screens.SettingsScreen
import com.henry.dalapp.ui.screens.SkillsScreen
import com.henry.dalapp.ui.screens.TerminalScreen
import com.henry.dalapp.ui.screens.WorkspaceScreen
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DalappApplication

        setContent {
            val vm: DalappViewModel = viewModel(factory = app.graph.metroViewModelFactory)
            val state by vm.uiState.collectAsStateWithLifecycle()
            val updateCheckState by vm.updateChecker.checkState.collectAsStateWithLifecycle()
            val updateInstallState by vm.updateChecker.installState.collectAsStateWithLifecycle()
            val context = LocalContext.current
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()

            LaunchedEffect(state.toastMessage) {
                state.toastMessage?.let { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    vm.clearToast()
                }
            }

            BackHandler(enabled = drawerState.isOpen || vm.navigator.current != Route.Chat) {
                if (drawerState.isOpen) {
                    scope.launch { drawerState.close() }
                } else {
                    vm.navigateBack()
                }
            }

            DalappTheme(
                themeMode = state.settings.themeMode,
                dynamicColor = state.settings.dynamicColor,
                amoledDark = state.settings.amoledDark,
                staticPalette = state.settings.staticPalette,
                fontScale = state.settings.fontScale,
            ) {
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = vm.navigator.current == Route.Chat,
                    drawerContent = {
                        DalappDrawerContent(
                            state = state,
                            updateCheckState = updateCheckState,
                            updateInstallState = updateInstallState,
                            onCheckUpdate = { vm.updateChecker.checkForUpdate(silent = false) },
                            onStartUpdate = { dl -> vm.updateChecker.startInAppUpdate(context, dl) },
                            onInstallUpdate = { file -> vm.updateChecker.installApk(context, file) },
                            onCancelUpdateDownload = vm.updateChecker::cancelDownload,
                            onSelectConversation = { id ->
                                vm.selectConversation(id)
                                scope.launch { drawerState.close() }
                            },
                            onNewChat = {
                                vm.startNewConversation()
                                scope.launch { drawerState.close() }
                            },
                            onPinConversation = vm::togglePinConversation,
                            onDeleteConversation = vm::deleteConversation,
                            onNavigate = { dest ->
                                vm.navigate(dest)
                                scope.launch { drawerState.close() }
                            },
                        )
                    },
                ) {
                    NavDisplay(
                        backStack = vm.navigator.backStack,
                        onBack = vm::navigateBack,
                        entryProvider = entryProvider {
                            entry<Route.Chat> {
                                ChatScreen(
                                    state = state,
                                    onOpenDrawer = { scope.launch { drawerState.open() } },
                                    onNewChat = vm::startNewConversation,
                                    onSend = vm::sendMessage,
                                    onStop = vm::stopGeneration,
                                    onSelectPreset = vm::selectPresetForCurrent,
                                    onSetReasoningLevel = vm::setReasoningLevel,
                                    onToggleApprovalMode = vm::toggleApprovalMode,
                                    onResolveApproval = vm::resolveApproval,
                                    onCompactContext = vm::compactCurrentConversation,
                                    onEditMessage = vm::editAndResend,
                                    onRegenerateMessage = vm::regenerateFrom,
                                    onTranslateMessage = vm::translateMessage,
                                    onDeleteMessage = vm::deleteMessage,
                                    onDismissError = vm::clearError,
                                    onConsumeDraftInsertion = vm::consumeDraftInsertion,
                                    onNavigate = vm::navigate,
                                    onAddAttachment = vm::addComposerAttachment,
                                    onRemoveAttachment = vm::removeComposerAttachment,
                                    onToggleSpeak = vm::toggleSpeak,
                                    onConsumeJumpTarget = vm::consumeJumpTarget,
                                    onShowMessage = vm::showToast,
                                    onSaveImage = vm::saveImageToGallery,
                                )
                            }

                            entry<Route.Search> {
                                MessageSearchScreen(
                                    conversations = state.conversations,
                                    onSearch = vm::searchMessages,
                                    onOpenConversation = vm::selectConversation,
                                    onOpenHit = vm::openSearchHit,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Capabilities> {
                                CapabilitiesScreen(
                                    settings = state.settings,
                                    onUpdate = vm::updateSettings,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Backup> {
                                BackupScreen(
                                    busy = state.media.backupBusy,
                                    onExport = vm::exportBackup,
                                    onImport = vm::importBackup,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Presets> {
                                PresetsScreen(
                                    profiles = state.providerProfiles,
                                    activePresetId = state.activePreset?.id,
                                    onBack = vm::navigateBack,
                                    onSelectPreset = { preset ->
                                        vm.selectPresetForCurrent(preset)
                                        vm.navigate(Route.Chat)
                                    },
                                    onSaveProfile = vm::saveProviderProfile,
                                    onDeleteProfile = vm::deleteProviderProfile,
                                    onFetchModels = vm::fetchModelsForProfile,
                                )
                            }

                            entry<Route.MemoryPersona> {
                                MemoryAndPersonaScreen(
                                    settings = state.settings,
                                    memories = state.memories,
                                    onSearchMemories = vm::searchMemories,
                                    onSavePersona = vm::savePersona,
                                    onSaveMemory = vm::saveMemoryDoc,
                                    onDeleteMemory = vm::deleteMemoryDoc,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Skills> {
                                SkillsScreen(
                                    skills = state.skills,
                                    activeSkillIds = state.activeSkillIds,
                                    onSaveSkill = vm::saveSkill,
                                    onToggleSkill = vm::toggleSkillEnabled,
                                    onDeleteSkill = vm::deleteSkill,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Mcp> {
                                McpServersScreen(
                                    servers = state.mcpServers,
                                    discoveredTools = state.mcpDiscoveredTools,
                                    onSaveServer = vm::saveMcpServer,
                                    onDeleteServer = vm::deleteMcpServer,
                                    onRefreshServer = vm::refreshMcpServerTools,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Workspace> {
                                WorkspaceScreen(
                                    status = state.workspaceStatus,
                                    memories = state.memories,
                                    listEntries = vm::listWorkspaceEntries,
                                    searchFiles = vm::searchWorkspaceFiles,
                                    readFile = vm::readWorkspaceFile,
                                    saveFile = vm::saveWorkspaceFile,
                                    createDirectory = vm::createWorkspaceDirectory,
                                    renameEntry = vm::renameWorkspaceEntry,
                                    deleteEntry = vm::deleteWorkspaceEntry,
                                    saveMemory = vm::saveMemoryDoc,
                                    deleteMemory = vm::deleteMemoryDoc,
                                    onQuoteToChat = vm::insertDraftSnippet,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Environments> {
                                EnvironmentsScreen(
                                    activeEnvironmentId = state.settings.activeEnvironmentId,
                                    sshEnvironments = state.sshEnvironments,
                                    onSelectEnvironment = vm::selectActiveEnvironment,
                                    onSaveSsh = vm::saveSshEnvironment,
                                    onDeleteSsh = vm::deleteSshEnvironment,
                                    onTestSsh = vm::testSshConnection,
                                    onOpenTerminal = { vm.navigate(Route.Terminal) },
                                    onOpenFiles = { vm.navigate(Route.Workspace) },
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Terminal> {
                                TerminalScreen(
                                    state = state.terminal,
                                    onConnect = vm::openTerminalSession,
                                    onSendCommand = vm::sendTerminalCommand,
                                    onSendRaw = vm::sendTerminalRaw,
                                    onClear = vm::clearTerminalOutput,
                                    onCloseSession = vm::closeTerminalSession,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Diagnostics> {
                                DiagnosticsScreen(
                                    usage = state.usageOverview,
                                    logs = state.requestLogs,
                                    onClearLogs = vm::clearRequestLogs,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Settings> {
                                SettingsHubScreen(
                                    state = state,
                                    onNavigate = vm::navigate,
                                    onBack = vm::navigateBack,
                                )
                            }

                            entry<Route.Appearance> {
                                SettingsScreen(
                                    settings = state.settings,
                                    onUpdate = vm::updateSettings,
                                    onBack = vm::navigateBack,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}
