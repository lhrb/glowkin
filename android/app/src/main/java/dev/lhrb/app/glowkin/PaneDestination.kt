package dev.lhrb.app.glowkin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChangesRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChangesViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatStatus
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.HistoryRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.HistoryViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalViewModel
import dev.lhrb.app.glowkin.features.connection.domain.*

@Composable
internal fun PaneDestination(
    destination: PaneDetail,
    state: ConnectionState,
    busy: Boolean,
    preview: PanePreview,
    connection: ConnectionController,
    chatViewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    changesViewModel: ChangesViewModel,
    terminalViewModel: TerminalViewModel,
    onBack: () -> Unit,
) {
    val pane = preview.takeIf {
        val target = it.selection?.target
        target?.windowId == destination.windowId && target.paneId == destination.paneId
    }
    val chosen = pane?.selection
    // The controller replaces the selection only after fresh inventory verifies Pi on the same target.
    if (chosen != null && pane.terminal != null) {
        TerminalRoute(terminalViewModel, chosen.uiKey, onBack)
        return
    }

    val workspace = state.snapshot?.workspace as? Workspace.Ready
    val workspacePane = if (chosen != null && state.endpoint == chosen.endpoint && state.snapshot?.revision == chosen.revision) {
        workspace?.findPane(chosen.target)
    } else null
    val title = workspacePane?.name ?: "Pi conversation"
    val closeTarget = pane?.chatCloseTarget(state)
    val closeBusy = busy || pane?.chatCloseBusy == true
    var confirmation by remember(chosen) { mutableStateOf<ClosePaneConfirmation?>(null) }
    confirmation?.let { shown ->
        ClosePaneDialog(shown, closeBusy || closeTarget != shown.target,
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                if (chosen != null) connection.closePane(shown.target, chosen)
            },
        )
    }
    val closeActions: @Composable RowScope.() -> Unit = {
        if (closeTarget != null) {
            PaneActions(closeTarget, closeBusy, isTerminal = false) {
                confirmation = ClosePaneConfirmation(closeTarget, title)
            }
        }
    }
    val close = state.closePaneResult?.target
    val instance = pane?.chat?.instanceId
    val showCloseNotice = close != null && chosen != null && close.endpoint == chosen.endpoint &&
        close.pane == chosen.target && close.bridgeRevision == chosen.revision &&
        (instance == null || close.instanceId == instance)
    DestinationScaffold(topBar = { AppHeader(title, onBack, actions = closeActions) }) { modifier ->
        if (pane == null || chosen == null) {
            // A restored key cannot authorize attaching to whatever is now running in this pane.
            ChatStatus("Pi conversation unavailable", "Go back and select the agent again.", modifier)
        } else {
            Column(modifier.fillMaxSize()) {
                if (showCloseNotice) ClosePaneNotice(state, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                PaneTabs(pane, chosen, state, chatViewModel, historyViewModel, changesViewModel, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PaneTabs(
    pane: PanePreview,
    chosen: PaneSelection,
    state: ConnectionState,
    chatViewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    changesViewModel: ChangesViewModel,
    modifier: Modifier,
) {
    val target = pane.liveWorkspaceTarget(state)
    val shownChanges by changesViewModel.uiState.collectAsStateWithLifecycle()
    val changeCount = shownChanges.snapshot?.files?.size?.takeIf {
        target != null && shownChanges.target == target && shownChanges.selectionKey === chosen.uiKey
    }
    val view = LocalView.current
    // Keep the selected tab through a disconnect or exit.
    key(chosen.endpoint, chosen.target, chosen.revision) {
        var tab by rememberSaveable { mutableStateOf(PiPaneTab.CHAT) }
        var diffReset by remember { mutableIntStateOf(0) }
        val chatState = key(chosen.uiKey, pane.chat?.instanceId) { rememberSaveableStateHolder() }
        fun selectTab(next: PiPaneTab) {
            if (tab != next) SoftwareKeyboardControllerCompat(view).hide()
            if (tab == PiPaneTab.CHANGES && next == tab) diffReset++
            tab = next
        }
        BackHandler(enabled = tab != PiPaneTab.CHAT) { selectTab(PiPaneTab.CHAT) }
        Column(modifier.fillMaxSize()) {
            if (target != null || tab != PiPaneTab.CHAT) {
                PiPaneTabs(tab, changeCount,
                    canOpenChanges = target != null || tab == PiPaneTab.CHANGES,
                    canOpenHistory = target != null || tab == PiPaneTab.HISTORY,
                    onSelect = ::selectTab)
            }
            HistoryRoute(
                viewModel = historyViewModel,
                selectionKey = chosen.uiKey,
                instanceId = pane.chat?.instanceId,
                visible = tab == PiPaneTab.HISTORY,
                onContinued = { selectTab(PiPaneTab.CHAT) },
                modifier = Modifier.weight(1f),
            )
            when (tab) {
                PiPaneTab.CHAT -> chatState.SaveableStateProvider("chat") {
                    ChatRoute(chatViewModel, chosen.uiKey, pane.chat?.instanceId, Modifier.weight(1f))
                }
                PiPaneTab.HISTORY -> Unit
                PiPaneTab.CHANGES -> ChangesRoute(
                    viewModel = changesViewModel,
                    selectionKey = chosen.uiKey,
                    instanceId = pane.chat?.instanceId,
                    diffReset = diffReset,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun PaneActions(
    closeTarget: ClosePaneTarget,
    busy: Boolean,
    isTerminal: Boolean,
    onClosePane: () -> Unit,
) {
    var expanded by remember(closeTarget) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = if (isTerminal) "Terminal actions" else "Conversation actions")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ClosePaneMenuItem(if (isTerminal) "Close" else "Close agent", closeTarget, busy) {
                expanded = false
                onClosePane()
            }
        }
    }
}
