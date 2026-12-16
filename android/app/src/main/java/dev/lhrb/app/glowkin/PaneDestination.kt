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
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.changes.ChangesRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.changes.ChangesViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatHeaderUi
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatStatus
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history.HistoryRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history.HistoryViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalRoute
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalViewModel
import dev.lhrb.app.glowkin.features.connection.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState

@Composable
internal fun PaneDestination(
    destination: PaneDetail,
    state: ConnectionState,
    preview: PanePreview,
    chatViewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    changesViewModel: ChangesViewModel,
    terminalViewModel: TerminalViewModel,
    onBack: () -> Unit,
    onResumeInFolder: () -> Unit,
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

    val shown by chatViewModel.uiState.collectAsStateWithLifecycle()
    val chat = shown.takeIf {
        chosen != null && it.selectionKey === chosen.uiKey && it.instanceId == pane.chat?.instanceId
    }
    val header = chat?.header ?: ChatHeaderUi()
    var confirmation by remember(chosen) { mutableStateOf<ClosePaneConfirmation?>(null) }
    confirmation?.let { request ->
        ClosePaneDialog(request, !header.canConfirmClose(request.target),
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                chat?.let { chatViewModel.close(it, request.target) }
            },
        )
    }
    val closeActions: @Composable RowScope.() -> Unit = {
        header.closeTarget?.let { target ->
            PaneActions(target, header.closeBusy, isTerminal = false) {
                confirmation = ClosePaneConfirmation(target, header.title)
            }
        }
    }
    DestinationScaffold(topBar = { AppHeader(header.title, onBack, actions = closeActions) }) { modifier ->
        if (pane == null || chosen == null) {
            // A restored key cannot authorize attaching to whatever is now running in this pane.
            ChatStatus("Pi conversation unavailable", "Go back and select the agent again.", modifier)
        } else {
            Column(modifier.fillMaxSize()) {
                ClosePaneNotice(header.closeNotice, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                PaneTabs(pane, chosen, state, chatViewModel, historyViewModel, changesViewModel,
                    Modifier.weight(1f), onResumeInFolder)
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
    onResumeInFolder: () -> Unit,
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
                    ChatRoute(chatViewModel, chosen.uiKey, pane.chat?.instanceId, Modifier.weight(1f), onResumeInFolder)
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
