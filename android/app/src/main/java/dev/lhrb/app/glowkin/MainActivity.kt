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
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListHeader
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListScreen
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.changes.ChangesViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatUiState
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history.HistoryViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalViewModel
import dev.lhrb.app.glowkin.features.connection.domain.PiActivity
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerViewModel
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.WithProjectPicker
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeChatDemo
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeChatRoute
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeChatViewModel
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumeScope
import dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android.ResumedDemoChat
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: ConnectionViewModel by viewModels()
    private val connection: ConnectionController get() = viewModel.connection
    private val bridgeSettingsViewModel: BridgeSettingsViewModel by viewModels {
        viewModelFactory { initializer { BridgeSettingsViewModel(connection, createSavedStateHandle()) } }
    }
    private val agentListViewModel: AgentListViewModel by viewModels {
        viewModelFactory { initializer { AgentListViewModel(connection) } }
    }
    private val projectPickerViewModel: ProjectPickerViewModel by viewModels()
    private val resumeChatViewModel: ResumeChatViewModel by viewModels {
        viewModelFactory { initializer { ResumeChatViewModel(ResumeChatDemo::load, ResumeChatDemo::resume) } }
    }
    private val chatViewModel: ChatViewModel by viewModels {
        viewModelFactory { initializer { ChatViewModel(connection) } }
    }
    private val historyViewModel: HistoryViewModel by viewModels {
        viewModelFactory { initializer { HistoryViewModel(connection) } }
    }
    private val changesViewModel: ChangesViewModel by viewModels {
        viewModelFactory { initializer { ChangesViewModel(connection) } }
    }
    private val terminalViewModel: TerminalViewModel by viewModels {
        viewModelFactory { initializer { TerminalViewModel(connection) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        connection.attachActivity()
        setContent {
            GlowkinTheme {
                AppNavigation()
            }
        }
    }

    @Composable
    private fun AppNavigation() {
        val presentation by connection.presentation.collectAsStateWithLifecycle()
        val settings by bridgeSettingsViewModel.uiState.collectAsStateWithLifecycle()
        val backStack = rememberNavBackStack(Agents)
        val active = backStack.last()
        val view = LocalView.current

        val goBack: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    SoftwareKeyboardControllerCompat(view).hide()
                    connection.clearPane()
                    backStack.removeLastOrNull()
                }
                BridgeSettings -> if (bridgeSettingsViewModel.leaveSettings()) backStack.removeLastOrNull()
                is ResumeSavedChat -> {
                    SoftwareKeyboardControllerCompat(view).hide()
                    resumeChatViewModel.leave()
                    backStack.removeLastOrNull()
                }
                is DemoChat -> backStack.removeLastOrNull()
            }
        }
        val openConnection: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    connection.clearPane()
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
                            bridge = presentation.projectBridge.takeIf { backStack.last() == Agents && !recoveryGate },
                        ) { openProject ->
                            AgentListScreen(
                                viewModel = agentListViewModel,
                                isActive = {
                                    backStack.last() == Agents && !bridgeSettingsViewModel.isRecoveryGated()
                                },
                                onPaneOpened = { target -> backStack.add(PaneDetail(target.windowId, target.paneId)) },
                                modifier = modifier,
                                onOpenProject = openProject,
                                onResumeSavedChat = {
                                    if (backStack.last() == Agents && !bridgeSettingsViewModel.isRecoveryGated()) {
                                        backStack.add(ResumeSavedChat(inCurrentFolder = false))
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
                        destination = destination,
                        state = presentation.state,
                        preview = presentation.pane,
                        chatViewModel = chatViewModel,
                        historyViewModel = historyViewModel,
                        changesViewModel = changesViewModel,
                        terminalViewModel = terminalViewModel,
                        onBack = goBack,
                        onResumeInFolder = {
                            if (backStack.last() == destination) {
                                SoftwareKeyboardControllerCompat(view).hide()
                                backStack.add(ResumeSavedChat(inCurrentFolder = true))
                            }
                        },
                    )
                }
                entry<ResumeSavedChat> { destination ->
                    val scope = if (destination.inCurrentFolder) ResumeScope.CURRENT_FOLDER else ResumeScope.ALL_PROJECTS
                    val blocker = if (destination.inCurrentFolder) {
                        val chat by chatViewModel.uiState.collectAsStateWithLifecycle()
                        val source = backStack.getOrNull(backStack.lastIndex - 1) as? PaneDetail
                        val pane = presentation.pane
                        val selection = pane.selection
                        chat.takeIf {
                            source != null && selection != null && selection.target.windowId == source.windowId &&
                                selection.target.paneId == source.paneId && it.selectionKey === selection.uiKey &&
                                it.instanceId == pane.chat?.instanceId
                        }.resumeBlocker()
                    } else null
                    ResumeChatRoute(
                        resumeChatViewModel, scope, blocker,
                        onBack = { if (backStack.last() == destination) goBack() },
                        onOpened = { chat ->
                            if (backStack.last() == destination) {
                                resumeChatViewModel.leave()
                                backStack[backStack.lastIndex] = DemoChat(chat.id)
                            }
                        },
                    )
                }
                entry<DemoChat> { destination ->
                    ResumeChatDemo.chats.firstOrNull { it.id == destination.sampleId }?.let {
                        ResumedDemoChat(it, onBack = { if (backStack.last() == destination) goBack() })
                    }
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
                sendNotice == PiSendNotice.HandedToPi || commands?.running == true || transcript.pendingDraft ||
                transcript.settingModel || sessionActionsLocked || stop.pending ->
                "The current chat is busy. Wait until it’s idle before switching chats."
            transcript.activity == null -> "The current chat is unavailable. Go back to check it."
            else -> null
        }
    }

    override fun onStart() {
        super.onStart()
        connection.start()
    }

    override fun onStop() {
        connection.stop()
        super.onStop()
    }
}
