package dev.lhrb.app.glowkin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalView
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dagger.hilt.android.AndroidEntryPoint
import dev.lhrb.app.glowkin.bridge.BridgeViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsViewModel
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerViewModel
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.WithProjectPicker
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeChatRoute
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeChatViewModel
import dev.lhrb.app.glowkin.features.resumechat.domain.ResumeScope
import dev.lhrb.app.glowkin.features.resumechat.domain.SavedChatRequest
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneDestination
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents.AgentListHeader
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents.AgentListScreen
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents.AgentListViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes.ChangesViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatUiState
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.history.HistoryViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalViewModel
import dev.lhrb.app.glowkin.features.workspace.domain.PiActivity
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: BridgeViewModel by viewModels()
    private val workspace get() = viewModel.workspace
    private val bridgeSettingsViewModel: BridgeSettingsViewModel by viewModels {
        viewModelFactory { initializer { BridgeSettingsViewModel(viewModel.connection, createSavedStateHandle()) } }
    }
    private val agentListViewModel: AgentListViewModel by viewModels {
        viewModelFactory { initializer { AgentListViewModel(workspace) } }
    }
    private val projectPickerViewModel: ProjectPickerViewModel by viewModels()
    private val resumeChatViewModel: ResumeChatViewModel by viewModels {
        viewModelFactory { initializer { ResumeChatViewModel(workspace) } }
    }
    private val chatViewModel: ChatViewModel by viewModels {
        viewModelFactory { initializer { ChatViewModel(workspace) } }
    }
    private val historyViewModel: HistoryViewModel by viewModels {
        viewModelFactory { initializer { HistoryViewModel(workspace) } }
    }
    private val changesViewModel: ChangesViewModel by viewModels {
        viewModelFactory { initializer { ChangesViewModel(workspace) } }
    }
    private val terminalViewModel: TerminalViewModel by viewModels {
        viewModelFactory { initializer { TerminalViewModel(workspace) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.attachActivity()
        setContent {
            GlowkinTheme {
                AppNavigation()
            }
        }
    }

    @Composable
    private fun AppNavigation() {
        val navigation by workspace.navigation.collectAsStateWithLifecycle()
        val settings by bridgeSettingsViewModel.uiState.collectAsStateWithLifecycle()
        val backStack = rememberNavBackStack(Agents)
        val active = backStack.last()
        val view = LocalView.current

        val goBack: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    SoftwareKeyboardControllerCompat(view).hide()
                    workspace.clearPane()
                    backStack.removeLastOrNull()
                }
                BridgeSettings -> if (bridgeSettingsViewModel.leaveSettings()) backStack.removeLastOrNull()
                is ResumeSavedChat -> {
                    if (resumeChatViewModel.leave()) {
                        SoftwareKeyboardControllerCompat(view).hide()
                        backStack.removeLastOrNull()
                    }
                }
            }
        }
        val openConnection: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    workspace.clearPane()
                    backStack[backStack.lastIndex] = BridgeSettings
                }
                Agents -> backStack.add(BridgeSettings)
            }
        }

        // Recovery is a connection gate, not a second history. Keep Agents' entry state behind it.
        val recoveryGate = settings.showRecoveryGate
        val entries = rememberDecoratedNavEntries(
            backStack = if (active == Agents && recoveryGate) backStack + BridgeSettings else backStack,
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
            entryProvider = entryProvider {
                entry<Agents> {
                    DestinationScaffold(topBar = { AgentListHeader(onConnection = openConnection) }) { modifier ->
                        WithProjectPicker(
                            viewModel = projectPickerViewModel,
                            bridge = navigation.projectBridge.takeIf { backStack.last() == Agents && !recoveryGate },
                        ) { openProject ->
                            AgentListScreen(
                                viewModel = agentListViewModel,
                                isActive = {
                                    backStack.last() == Agents && !bridgeSettingsViewModel.isRecoveryGated()
                                },
                                onPaneOpened = { target -> backStack.add(PaneDetail(target.windowId, target.paneId)) },
                                modifier = modifier,
                                onOpenProject = openProject,
                                onResumeSavedChat = navigation.savedChats?.let { bridge ->
                                    {
                                        if (backStack.last() == Agents && !bridgeSettingsViewModel.isRecoveryGated()) {
                                            resumeChatViewModel.start(SavedChatRequest(bridge))
                                            backStack.add(ResumeSavedChat(inCurrentFolder = false))
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                entry<BridgeSettings> {
                    BridgeSettingsRoute(
                        viewModel = bridgeSettingsViewModel,
                        onBack = goBack.takeIf { backStack.last() == BridgeSettings },
                        onReconnect = {
                            when (backStack.last()) {
                                BridgeSettings -> if (bridgeSettingsViewModel.leaveSettings(requireConfirmation = true)) {
                                    backStack.removeLastOrNull()
                                }
                                Agents -> bridgeSettingsViewModel.leaveSettings(requireConfirmation = true)
                            }
                        },
                    )
                }
                entry<PaneDetail> { destination ->
                    PaneDestination(
                        pane = navigation.pane?.takeIf { it.matches(destination.windowId, destination.paneId) },
                        chatViewModel = chatViewModel,
                        historyViewModel = historyViewModel,
                        changesViewModel = changesViewModel,
                        terminalViewModel = terminalViewModel,
                        onBack = goBack,
                        onResumeInFolder = navigation.savedChatsInFolder?.takeIf {
                            navigation.pane?.matches(destination.windowId, destination.paneId) == true
                        }?.let { request ->
                            {
                                if (backStack.last() == destination) {
                                    SoftwareKeyboardControllerCompat(view).hide()
                                    resumeChatViewModel.start(request)
                                    backStack.add(ResumeSavedChat(inCurrentFolder = true))
                                }
                            }
                        },
                    )
                }
                entry<ResumeSavedChat> { destination ->
                    val scope = if (destination.inCurrentFolder) ResumeScope.CURRENT_FOLDER else ResumeScope.ALL_PROJECTS
                    val blocker = if (destination.inCurrentFolder) {
                        val chat by chatViewModel.uiState.collectAsStateWithLifecycle()
                        val source = backStack.getOrNull(backStack.lastIndex - 1) as? PaneDetail
                        val pane = navigation.pane
                        chat.takeIf {
                            source != null && pane != null && pane.matches(source.windowId, source.paneId) &&
                                it.selectionKey === pane.key && it.instanceId == pane.instanceId
                        }.resumeBlocker()
                    } else null
                    ResumeChatRoute(
                        resumeChatViewModel, scope, blocker,
                        onBack = { if (backStack.last() == destination) goBack() },
                        onOpened = { request, target ->
                            val onPicker = backStack.last() == destination
                            val originIsCurrent = if (destination.inCurrentFolder) {
                                val source = request.source?.pane
                                source != null && backStack.getOrNull(backStack.lastIndex - 1) == PaneDetail(source.windowId, source.paneId)
                            } else request.source == null && backStack.getOrNull(backStack.lastIndex - 1) == Agents
                            if (onPicker && originIsCurrent && workspace.openVerifiedSavedChat(request, target)) {
                                SoftwareKeyboardControllerCompat(view).hide()
                                if (destination.inCurrentFolder) backStack.removeLastOrNull()
                                backStack[backStack.lastIndex] = PaneDetail(target.pane.windowId, target.pane.paneId)
                                true
                            } else false
                        },
                    )
                }
            },
        )
        val connectionGate = when (active) {
            Agents -> recoveryGate
            BridgeSettings -> !settings.canLeave
            else -> false
        }
        NavDisplay(
            // At the gate there is no in-app Back destination; system Back leaves the app.
            entries = if (connectionGate) entries.takeLast(1) else entries,
            onBack = goBack,
        )
    }

    private fun ChatUiState?.resumeBlocker(): String? {
        val transcript = this?.transcript
        return when {
            this == null || transcript == null -> "The current chat is unavailable. Go back to check it."
            !transcript.draft.isNullOrEmpty() || !draftRecovery.isNullOrEmpty() || !commands?.text.isNullOrEmpty() ->
                "Go back and send or clear your draft before switching chats."
            transcript.queued || transcript.activity?.let { it != PiActivity.IDLE } == true || sending ||
                (sendNotice == PiSendNotice.HandedToPi || sendNotice is PiSendNotice.Unconfirmed) || commands?.running == true || transcript.pendingDraft ||
                transcript.settingModel || sessionActionsLocked || stop.pending ->
                "The current chat is busy. Wait until it’s idle before switching chats."
            transcript.activity == null -> "The current chat is unavailable. Go back to check it."
            else -> null
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.start()
    }

    override fun onStop() {
        viewModel.stop()
        super.onStop()
    }
}
