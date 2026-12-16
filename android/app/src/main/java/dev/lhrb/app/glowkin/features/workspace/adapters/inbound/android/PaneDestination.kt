package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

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
import dev.lhrb.app.glowkin.AppHeader
import dev.lhrb.app.glowkin.DestinationScaffold
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes.ChangesRoute
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes.ChangesViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatHeaderUi
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatRoute
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatStatus
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.history.HistoryRoute
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.history.HistoryViewModel
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalRoute
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalViewModel
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneTarget

@Composable
internal fun PaneDestination(
    pane: PaneNavigation?,
    chatViewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    changesViewModel: ChangesViewModel,
    terminalViewModel: TerminalViewModel,
    onBack: () -> Unit,
    onResumeInFolder: (() -> Unit)?,
) {
    // The coordinator replaces the selection only after fresh inventory verifies Pi on the same target.
    if (pane?.terminal == true) {
        TerminalRoute(terminalViewModel, pane.key, onBack)
        return
    }

    val shown by chatViewModel.uiState.collectAsStateWithLifecycle()
    val chat = shown.takeIf {
        pane != null && it.selectionKey === pane.key && it.instanceId == pane.instanceId
    }
    val header = chat?.header ?: ChatHeaderUi()
    var confirmation by remember(pane?.key) { mutableStateOf<ClosePaneConfirmation?>(null) }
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
        if (pane == null) {
            // A restored key cannot authorize attaching to whatever is now running in this pane.
            ChatStatus("Pi conversation unavailable", "Go back and select the agent again.", modifier)
        } else {
            Column(modifier.fillMaxSize()) {
                ClosePaneNotice(header.closeNotice, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                PaneTabs(pane, chatViewModel, historyViewModel, changesViewModel,
                    Modifier.weight(1f), onResumeInFolder)
            }
        }
    }
}

@Composable
private fun PaneTabs(
    pane: PaneNavigation,
    chatViewModel: ChatViewModel,
    historyViewModel: HistoryViewModel,
    changesViewModel: ChangesViewModel,
    modifier: Modifier,
    onResumeInFolder: (() -> Unit)?,
) {
    val target = pane.liveTarget
    val shownChanges by changesViewModel.uiState.collectAsStateWithLifecycle()
    val changeCount = shownChanges.snapshot?.files?.size?.takeIf {
        target != null && shownChanges.target == target && shownChanges.selectionKey === pane.key
    }
    val view = LocalView.current
    // Keep the selected tab through a disconnect or exit.
    key(pane.endpoint, pane.target, pane.revision) {
        var tab by rememberSaveable { mutableStateOf(PiPaneTab.CHAT) }
        var diffReset by remember { mutableIntStateOf(0) }
        val chatState = key(pane.key, pane.instanceId) { rememberSaveableStateHolder() }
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
                selectionKey = pane.key,
                instanceId = pane.instanceId,
                visible = tab == PiPaneTab.HISTORY,
                onContinued = { selectTab(PiPaneTab.CHAT) },
                modifier = Modifier.weight(1f),
            )
            when (tab) {
                PiPaneTab.CHAT -> chatState.SaveableStateProvider("chat") {
                    ChatRoute(chatViewModel, pane.key, pane.instanceId, Modifier.weight(1f), onResumeInFolder)
                }
                PiPaneTab.HISTORY -> Unit
                PiPaneTab.CHANGES -> ChangesRoute(
                    viewModel = changesViewModel,
                    selectionKey = pane.key,
                    instanceId = pane.instanceId,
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
