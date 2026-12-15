package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.ClosePaneConfirmation
import dev.lhrb.app.glowkin.ClosePaneDialog
import dev.lhrb.app.glowkin.ClosePaneNotice
import dev.lhrb.app.glowkin.PaneActions
import dev.lhrb.app.glowkin.TerminalScreen

@Composable
internal fun TerminalRoute(viewModel: TerminalViewModel, selectionKey: Any, onBack: () -> Unit) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown.takeIf { it.selectionKey === selectionKey } ?: TerminalUiState()
    val closeTarget = state.closeTarget
    key(selectionKey) {
        var confirmation by remember { mutableStateOf<ClosePaneConfirmation?>(null) }
        confirmation?.let { dialog ->
            ClosePaneDialog(
                dialog,
                busy = state.closeBusy || closeTarget != dialog.target,
                onDismiss = { confirmation = null },
                onConfirm = {
                    confirmation = null
                    viewModel.close(state, dialog.target)
                },
            )
        }
        TerminalScreen(
            workingDirectory = state.workingDirectory,
            output = state.output,
            draft = state.draft,
            statusMessage = state.statusMessage,
            sendFeedback = state.sendFeedback,
            commandError = state.commandError,
            showInput = state.showInput,
            inputEnabled = state.canInput,
            onEdit = { viewModel.editDraft(state, it) },
            onSubmit = { viewModel.submit(state) },
            onKey = { viewModel.sendKey(state, it) },
            onBack = onBack,
            actions = {
                if (closeTarget != null) {
                    PaneActions(closeTarget, state.closeBusy, isTerminal = true) {
                        confirmation = ClosePaneConfirmation(closeTarget, state.workingDirectory ?: "Terminal")
                    }
                }
            },
            notice = { ClosePaneNotice(state.closeNotice, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) },
        )
    }
}
