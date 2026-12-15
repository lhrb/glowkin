package dev.lhrb.app.glowkin

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatStatus
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ChatViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.connection.domain.*

@Composable
internal fun PaneDestination(
    destination: PaneDetail,
    state: ConnectionState,
    busy: Boolean,
    preview: PanePreview,
    connection: ConnectionController,
    chatViewModel: ChatViewModel,
    onBack: () -> Unit,
) {
    val pane = preview.takeIf {
        val target = it.selection?.target
        target?.windowId == destination.windowId && target.paneId == destination.paneId
    }
    val chosen = pane?.selection
    val workspace = state.snapshot?.workspace as? Workspace.Ready
    val workspacePane = if (chosen != null && state.endpoint == chosen.endpoint && state.snapshot?.revision == chosen.revision) {
        workspace?.findPane(chosen.target)
    } else null
    val terminal = pane?.terminal
    val title = if (terminal != null) workspacePane?.workingDirectory ?: "Terminal" else workspacePane?.name ?: "Pi conversation"
    val closeTarget = if (terminal != null) pane.terminalCloseTarget(state) else pane?.chatCloseTarget(state)
    val closeBusy = busy || (terminal == null && pane?.chatCloseBusy == true)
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
            PaneActions(closeTarget, closeBusy, isTerminal = terminal != null) {
                confirmation = ClosePaneConfirmation(closeTarget, title)
            }
        }
    }
    val close = state.closePaneResult?.target
    val instance = pane?.chat?.instanceId
    val showCloseNotice = close != null && chosen != null && close.endpoint == chosen.endpoint &&
        close.pane == chosen.target && close.bridgeRevision == chosen.revision &&
        if (terminal != null) close.instanceId == null else instance == null || close.instanceId == instance
    if (chosen != null && terminal != null) {
        TerminalScreen(
            workingDirectory = workspacePane?.workingDirectory,
            pane = terminal,
            showInput = state.endpoint == chosen.endpoint && state.snapshot?.revision == chosen.revision &&
                state.snapshot?.terminalInputEnabled == true,
            canInput = !busy && chosen.allowsTerminalInput(state),
            onEdit = { connection.editTerminalDraft(chosen, it) },
            onSubmit = { connection.submitTerminal(chosen) },
            onKey = { connection.sendTerminalKey(chosen, it) },
            onBack = onBack,
            actions = closeActions,
            notice = {
                if (showCloseNotice) ClosePaneNotice(state, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            },
        )
        return
    }
    DestinationScaffold(topBar = { AppHeader(title, onBack, actions = closeActions) }) { modifier ->
        if (pane == null || chosen == null) {
            // A restored key cannot authorize attaching to whatever is now running in this pane.
            ChatStatus("Pi conversation unavailable", "Go back and select the agent again.", modifier)
        } else {
            Column(modifier.fillMaxSize()) {
                if (showCloseNotice) ClosePaneNotice(state, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                PaneTabs(pane, chosen, state, busy, connection, chatViewModel, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PaneTabs(
    pane: PanePreview,
    chosen: PaneSelection,
    state: ConnectionState,
    busy: Boolean,
    connection: ConnectionController,
    chatViewModel: ChatViewModel,
    modifier: Modifier,
) {
    val target = pane.liveWorkspaceTarget(state)
    val changes = pane.changes
    val history = pane.history
    val view = LocalView.current
    // Keep History selected through a disconnect or exit; the controller still invalidates its reads.
    key(chosen.endpoint, chosen.target, chosen.revision) {
        var tab by remember { mutableStateOf(PiPaneTab.CHAT) }
        var selectedPath by remember(changes?.snapshot, target) { mutableStateOf<String?>(null) }
        val chatState = key(chosen.uiKey, pane.chat?.instanceId) { rememberSaveableStateHolder() }
        val needsRead = changes == null || (changes.committed && changes.snapshot == null &&
            changes.request == null && changes.readFailure == null)
        LaunchedEffect(tab, target, needsRead) {
            if (tab == PiPaneTab.CHANGES && target != null && needsRead) connection.refreshGitChanges(target)
        }
        LaunchedEffect(tab, target, chosen) {
            if (tab == PiPaneTab.HISTORY && target != null) connection.refreshPiHistory(chosen, target)
        }
        fun selectTab(next: PiPaneTab) {
            if (tab != next) SoftwareKeyboardControllerCompat(view).hide()
            selectedPath = null
            tab = next
        }
        LaunchedEffect(history?.notice) {
            if (history?.notice == PiHistoryNotice.SUCCEEDED && tab == PiPaneTab.HISTORY) selectTab(PiPaneTab.CHAT)
        }
        BackHandler(enabled = tab != PiPaneTab.CHAT) {
            if (tab == PiPaneTab.CHANGES && selectedPath != null) selectedPath = null else selectTab(PiPaneTab.CHAT)
        }
        Column(modifier.fillMaxSize()) {
            if (target != null || tab != PiPaneTab.CHAT) {
                PiPaneTabs(tab, changes?.snapshot?.files?.size?.takeIf { target != null },
                    canOpenChanges = target != null || tab == PiPaneTab.CHANGES,
                    canOpenHistory = target != null || tab == PiPaneTab.HISTORY,
                    onSelect = ::selectTab)
            }
            when (tab) {
                PiPaneTab.CHAT -> chatState.SaveableStateProvider("chat") {
                    ChatRoute(chatViewModel, chosen.uiKey, pane.chat?.instanceId, Modifier.weight(1f))
                }
                PiPaneTab.HISTORY -> LivePiHistory(
                    history = history,
                    live = target != null,
                    exited = pane.route == PiPaneRoute.Exited,
                    inputEnabled = pane.chat?.snapshot?.inputEnabled == true,
                    canContinue = pane.historyDraft(state, busy) != null,
                    onRefresh = {
                        if (target != null) connection.refreshPiHistory(chosen, target, checkAgain = true)
                    },
                    onContinue = { snapshot, id, summarize ->
                        if (target != null) connection.navigatePiHistory(chosen, target, snapshot, id, summarize)
                    },
                    modifier = Modifier.weight(1f),
                )
                PiPaneTab.CHANGES -> {
                    val snapshot = changes?.snapshot
                    LivePiChanges(
                        changes = changes,
                        live = target != null,
                        selectedPath = selectedPath,
                        onSelectFile = { selectedPath = it },
                        onSelectPaths = { paths ->
                            if (target != null && snapshot != null) connection.selectGitPaths(target, snapshot, paths)
                        },
                        onMessage = { if (target != null) connection.editGitMessage(target, it) },
                        onRefresh = { if (target != null) connection.refreshGitChanges(target) },
                        onCommit = {
                            if (target != null && snapshot != null) {
                                SoftwareKeyboardControllerCompat(view).hide()
                                connection.commitGitChanges(target, snapshot)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PaneActions(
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
