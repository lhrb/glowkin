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
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.AgentListViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.BridgeSettingsRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.BridgeSettingsViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChangesViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.HistoryViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalViewModel
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerViewModel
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

    override fun onStart() {
        super.onStart()
        connection.start()
    }

    override fun onStop() {
        connection.stop()
        super.onStop()
    }
}
