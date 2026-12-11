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
import com.henry.dalapp.ui.DalappDestination
import com.henry.dalapp.ui.DalappViewModel
import com.henry.dalapp.ui.screens.ChatScreen
import com.henry.dalapp.ui.screens.DalappDrawerContent
import com.henry.dalapp.ui.screens.DiagnosticsScreen
import com.henry.dalapp.ui.screens.MemoryAndPersonaScreen
import com.henry.dalapp.ui.screens.PresetsScreen
import com.henry.dalapp.ui.screens.SettingsScreen
import com.henry.dalapp.ui.screens.WorkspaceScreen
import com.henry.dalapp.ui.theme.DalappTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as DalappApplication

        setContent {
            val vm: DalappViewModel = viewModel(factory = DalappViewModel.Factory(app))
            val state by vm.uiState.collectAsStateWithLifecycle()
            val context = LocalContext.current
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()

            LaunchedEffect(state.toastMessage) {
                state.toastMessage?.let { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    vm.clearToast()
                }
            }

            BackHandler(enabled = drawerState.isOpen || state.destination != DalappDestination.CHAT) {
                if (drawerState.isOpen) {
                    scope.launch { drawerState.close() }
                } else {
                    vm.navigate(DalappDestination.CHAT)
                }
            }

            DalappTheme(settings = state.settings) {
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = state.destination == DalappDestination.CHAT,
                    drawerContent = {
                        DalappDrawerContent(
                            state = state,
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
                    when (state.destination) {
                        DalappDestination.CHAT -> ChatScreen(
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
                        )

                        DalappDestination.PRESETS -> PresetsScreen(
                            presets = state.presets,
                            activePresetId = state.activePreset?.id,
                            onBack = { vm.navigate(DalappDestination.CHAT) },
                            onSelectPreset = { preset ->
                                vm.selectPresetForCurrent(preset)
                                vm.navigate(DalappDestination.CHAT)
                            },
                            onSavePreset = vm::savePreset,
                            onDeletePreset = vm::deletePreset,
                            onFetchModels = vm::fetchModelsForPreset,
                        )

                        DalappDestination.MEMORY_PERSONA -> MemoryAndPersonaScreen(
                            settings = state.settings,
                            memories = state.memories,
                            onSearchMemories = vm::searchMemories,
                            onSavePersona = vm::savePersona,
                            onSaveMemory = vm::saveMemoryDoc,
                            onDeleteMemory = vm::deleteMemoryDoc,
                            onBack = { vm.navigate(DalappDestination.CHAT) },
                        )

                        DalappDestination.WORKSPACE -> WorkspaceScreen(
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
                            onBack = { vm.navigate(DalappDestination.CHAT) },
                        )

                        DalappDestination.DIAGNOSTICS -> DiagnosticsScreen(
                            usage = state.usageOverview,
                            logs = state.requestLogs,
                            onClearLogs = vm::clearRequestLogs,
                            onBack = { vm.navigate(DalappDestination.CHAT) },
                        )

                        DalappDestination.SETTINGS -> SettingsScreen(
                            settings = state.settings,
                            onUpdate = vm::updateSettings,
                            onBack = { vm.navigate(DalappDestination.CHAT) },
                        )
                    }
                }
            }
        }
    }
}
