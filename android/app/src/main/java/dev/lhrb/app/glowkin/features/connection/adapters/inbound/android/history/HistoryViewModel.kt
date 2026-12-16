package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionPresentation
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.connection.domain.PiHistoryNavigationState
import dev.lhrb.app.glowkin.features.connection.domain.PiHistoryNotice
import dev.lhrb.app.glowkin.features.connection.domain.PiHistorySnapshot
import dev.lhrb.app.glowkin.features.connection.domain.PiPaneRoute
import dev.lhrb.app.glowkin.features.connection.domain.PiWorkspaceTarget
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// The retained connection adapter runs History operations under the shared network and draft guards.
internal interface HistoryActions {
    val presentation: StateFlow<ConnectionPresentation>
    fun refreshPiHistory(chosen: PaneSelection, target: PiWorkspaceTarget, checkAgain: Boolean)
    fun navigatePiHistory(
        chosen: PaneSelection,
        target: PiWorkspaceTarget,
        shown: PiHistorySnapshot,
        nodeId: String,
        summarize: Boolean,
    )
    fun acknowledgeHistoryContinuation(chosen: PaneSelection, target: PiWorkspaceTarget)
}

internal data class HistoryUiState(
    val selectionKey: Any? = null,
    val instanceId: String? = null,
    val target: PiWorkspaceTarget? = null,
    val snapshot: PiHistorySnapshot? = null,
    val loading: Boolean = false,
    val notice: String? = null,
    val refreshLabel: String? = null,
    val canContinue: Boolean = false,
    val continuation: PiWorkspaceTarget? = null,
)

internal class HistoryViewModel(private val actions: HistoryActions) : ViewModel() {
    val uiState: StateFlow<HistoryUiState> = actions.presentation
        .map { it.toHistoryUiState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, actions.presentation.value.toHistoryUiState())

    fun open(shown: HistoryUiState) = read(shown, checkAgain = false)

    fun refresh(shown: HistoryUiState) = read(shown, checkAgain = true)

    private fun read(shown: HistoryUiState, checkAgain: Boolean) {
        val target = shown.target ?: return
        val current = actions.presentation.value
        val chosen = current.selectionFor(shown) ?: return
        if (current.pane.liveWorkspaceTarget(current.state) == target && current.pane.historyContinuation != target) {
            actions.refreshPiHistory(chosen, target, checkAgain)
        }
    }

    fun continueFrom(shown: HistoryUiState, nodeId: String, summarize: Boolean) {
        val target = shown.target ?: return
        val snapshot = shown.snapshot ?: return
        val current = actions.presentation.value
        val chosen = current.selectionFor(shown) ?: return
        val latest = current.toHistoryUiState()
        if (shown.canContinue && latest.canContinue && latest.target == target && latest.snapshot === snapshot) {
            actions.navigatePiHistory(chosen, target, snapshot, nodeId, summarize)
        }
    }

    fun acknowledgeContinuation(shown: HistoryUiState): Boolean {
        val target = shown.continuation ?: return false
        val current = actions.presentation.value
        val chosen = current.selectionFor(shown) ?: return false
        if (current.pane.historyContinuation != target) return false
        actions.acknowledgeHistoryContinuation(chosen, target)
        return true
    }

    private fun ConnectionPresentation.selectionFor(shown: HistoryUiState): PaneSelection? =
        pane.selection?.takeIf { it.uiKey === shown.selectionKey && pane.chat?.instanceId == shown.instanceId }
}

private fun ConnectionPresentation.toHistoryUiState(): HistoryUiState {
    val chosen = pane.selection ?: return HistoryUiState()
    val instance = pane.chat?.instanceId
    val target = pane.liveWorkspaceTarget(state)
    val continuation = pane.historyContinuation?.takeIf {
        it.endpoint == chosen.endpoint && it.pane == chosen.target && it.bridgeRevision == chosen.revision &&
            it.instanceId == instance
    }
    val history = pane.history
    val snapshot = history?.snapshot?.takeIf { target != null }
    val checking = history?.operationId != null
    val reading = history?.reading == true
    val pendingElsewhere = snapshot?.navigation?.state == PiHistoryNavigationState.PENDING
    val canMove = snapshot != null && pane.historyDraft(state, busy) != null
    val exited = pane.route == PiPaneRoute.Exited || history?.notice == PiHistoryNotice.EXITED
    val notice = when {
        exited -> "Pi exited. Open another conversation from Agents."
        target == null -> "History unavailable. Reconnect to the same Pi conversation."
        reading && checking -> "Waiting for Pi to confirm the new history point…"
        reading -> "Reading history…"
        history?.notice != null -> history.notice.message(checking)
        pendingElsewhere -> "Pi is changing the history point. Refresh to check again."
        snapshot == null -> null
        pane.chat?.snapshot?.inputEnabled != true -> "History is read-only. Continuing requires Pi input on the PC bridge."
        !canMove && snapshot.nodes.any { it.id != snapshot.currentId } ->
            "To continue, wait for Pi to be idle and clear the shared draft in Chat."
        else -> null
    }
    return HistoryUiState(
        selectionKey = chosen.uiKey,
        instanceId = instance,
        target = target,
        snapshot = snapshot,
        loading = reading && target != null,
        notice = notice,
        refreshLabel = if (target != null && !reading && !exited) {
            if (checking) "Check again" else "Refresh history"
        } else null,
        canContinue = canMove && !reading && !checking && !pendingElsewhere && continuation == null,
        continuation = continuation,
    )
}

private fun PiHistoryNotice.message(checking: Boolean): String? = when (this) {
    PiHistoryNotice.DISABLED -> "History or Pi input is disabled on the PC bridge."
    PiHistoryNotice.UNSUPPORTED -> "Pi History is unsupported. Update the PC bridge and Pi extension."
    PiHistoryNotice.CONFLICT -> "Pi couldn’t continue from that point. Refresh history and check the draft."
    PiHistoryNotice.EXITED -> "Pi exited. Open another conversation from Agents."
    PiHistoryNotice.UNAVAILABLE -> "Couldn’t read history. Refresh to try again."
    PiHistoryNotice.INVALID -> "The bridge rejected the history request. Refresh history."
    PiHistoryNotice.BUSY -> "The bridge is busy. Try again."
    PiHistoryNotice.SUCCEEDED -> null
    PiHistoryNotice.CANCELLED -> "Pi cancelled the move. The conversation was not switched by this request."
    PiHistoryNotice.UNCERTAIN -> if (checking) "The move wasn’t confirmed. Check again or review the conversation on PC."
        else "The previous move wasn’t confirmed. Review the current point before continuing."
    PiHistoryNotice.CHAT_UNAVAILABLE -> "Pi confirmed the move, but Chat couldn’t refresh. Check again."
}
