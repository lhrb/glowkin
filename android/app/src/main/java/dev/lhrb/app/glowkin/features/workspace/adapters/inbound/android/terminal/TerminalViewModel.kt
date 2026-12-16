package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.closePaneMessage
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspacePresentation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.TerminalCommandError
import dev.lhrb.app.glowkin.features.workspace.domain.TerminalInputKey
import dev.lhrb.app.glowkin.features.workspace.domain.Workspace
import dev.lhrb.app.glowkin.features.workspace.domain.validateTerminalCommand
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// Use the retained controller for connection use cases and guarded, foreground I/O, as Chat does.
internal interface TerminalActions {
    val presentation: StateFlow<WorkspacePresentation>
    fun editTerminalDraft(chosen: PaneSelection, text: String)
    fun submitTerminal(chosen: PaneSelection)
    fun sendTerminalKey(chosen: PaneSelection, key: TerminalInputKey)
    fun closePane(target: ClosePaneTarget, chosen: PaneSelection?)
}

internal data class TerminalUiState(
    val selectionKey: Any? = null,
    val workingDirectory: String? = null,
    val output: String? = null,
    val draft: String = "",
    val status: TerminalStatus = TerminalStatus.LOADING,
    val showInput: Boolean = false,
    val canInput: Boolean = false,
    val commandError: String? = null,
    val sendFeedback: String? = null,
    val closeTarget: ClosePaneTarget? = null,
    val closeBusy: Boolean = false,
    val closeNotice: String? = null,
) {
    val statusMessage: String?
        get() = when (status) {
            TerminalStatus.LOADING -> "Reading terminal…"
            TerminalStatus.LIVE -> if (showInput) null else "Read-only terminal."
            TerminalStatus.REFRESHING -> "Refreshing terminal…"
            TerminalStatus.UNAVAILABLE -> "Terminal temporarily unavailable."
            TerminalStatus.TARGET_UNAVAILABLE -> "This terminal is no longer available."
            TerminalStatus.WAITING_FOR_PI ->
                "Pi detected, but the bridge hasn’t verified structured chat. If Pi exited, go back and reopen the terminal."
        }
}

internal class TerminalViewModel(private val actions: TerminalActions) : ViewModel() {
    val uiState: StateFlow<TerminalUiState> = actions.presentation
        .map(WorkspacePresentation::toTerminalUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, actions.presentation.value.toTerminalUiState())

    fun editDraft(shown: TerminalUiState, text: String) = withCurrent(shown) { chosen, current ->
        if (shown.canInput && current.canInput) actions.editTerminalDraft(chosen, text)
    }

    fun submit(shown: TerminalUiState) = withCurrent(shown) { chosen, current ->
        if (shown.canInput && current.canInput && shown.draft == current.draft &&
            current.draft.isNotEmpty() && current.commandError == null) actions.submitTerminal(chosen)
    }

    fun sendKey(shown: TerminalUiState, key: TerminalInputKey) = withCurrent(shown) { chosen, current ->
        if (shown.canInput && current.canInput &&
            (key != TerminalInputKey.ENTER || (shown.draft.isEmpty() && current.draft.isEmpty()))) {
            actions.sendTerminalKey(chosen, key)
        }
    }

    fun close(shown: TerminalUiState, target: ClosePaneTarget) = withCurrent(shown) { chosen, current ->
        if (!shown.closeBusy && !current.closeBusy && shown.closeTarget == target && current.closeTarget == target) {
            actions.closePane(target, chosen)
        }
    }

    private inline fun withCurrent(shown: TerminalUiState, action: (PaneSelection, TerminalUiState) -> Unit) {
        // Read the latest result, not a possibly delayed UI emission. Identical pane IDs do not imply the same selection.
        val result = actions.presentation.value
        val chosen = result.pane.selection ?: return
        if (!chosen.terminal || chosen.uiKey !== shown.selectionKey || result.pane.terminal == null) return
        action(chosen, result.toTerminalUiState())
    }
}

private fun WorkspacePresentation.toTerminalUiState(): TerminalUiState {
    val chosen = pane.selection?.takeIf { it.terminal } ?: return TerminalUiState()
    val terminal = pane.terminal ?: return TerminalUiState()
    val snapshot = state.snapshot?.takeIf { state.endpoint == chosen.endpoint && it.revision == chosen.revision }
    val close = state.feedback.closePaneResult?.target
    val showCloseNotice = close != null && close.endpoint == chosen.endpoint && close.pane == chosen.target &&
        close.bridgeRevision == chosen.revision && close.instanceId == null
    return TerminalUiState(
        selectionKey = chosen.uiKey,
        workingDirectory = (snapshot?.workspace as? Workspace.Ready)?.findPane(chosen.target)?.workingDirectory,
        output = terminal.output,
        draft = terminal.draft,
        status = terminal.status,
        showInput = snapshot?.terminalInputEnabled == true,
        canInput = !busy && terminal.status == TerminalStatus.LIVE && chosen.allowsTerminalInput(state),
        commandError = when (validateTerminalCommand(terminal.draft)) {
            TerminalCommandError.NOT_SINGLE_LINE -> "Use one line without control characters."
            TerminalCommandError.INVALID_CHARACTERS -> "The command contains invalid characters."
            TerminalCommandError.TOO_LONG -> "Commands are limited to 256 UTF-8 bytes."
            null -> null
        },
        sendFeedback = when (terminal.sendOutcome) {
            ChangeOutcome.UNCERTAIN -> "Delivery uncertain. Check the terminal before sending again."
            ChangeOutcome.REJECTED, ChangeOutcome.LAST_PANE -> "Input rejected by the bridge."
            ChangeOutcome.TARGET_UNAVAILABLE -> "Input not sent. This terminal is unavailable or no longer accepts input."
            ChangeOutcome.NOT_CONNECTED -> "Input not sent. Bridge disconnected."
            ChangeOutcome.RECONCILIATION_REQUIRED -> "Input not sent. The bridge is busy."
            ChangeOutcome.APPLIED, null -> null
        },
        closeTarget = pane.terminalCloseTarget(state),
        closeBusy = busy,
        closeNotice = state.closePaneMessage.takeIf { showCloseNotice },
    )
}
