package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceState
import dev.lhrb.app.glowkin.features.connection.domain.PaneMode
import dev.lhrb.app.glowkin.features.connection.domain.PaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.Workspace
import dev.lhrb.app.glowkin.features.connection.domain.WorkspacePane
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// Access to the existing connection use cases through the adapter that owns foreground I/O.
internal interface AgentListActions {
    val agentListResult: StateFlow<AgentListResult>
    fun retry()
    fun startAgent(shown: WorkspaceState, anchor: WorkspacePane)
    fun selectPane(shown: WorkspaceState, target: PaneTarget): Boolean
    fun closePane(target: ClosePaneTarget)
}

internal data class AgentListResult(
    val connection: WorkspaceState = WorkspaceState(),
    val actionError: String? = null,
    val mutating: Boolean = false,
)

internal data class AgentListUiState(
    val connection: WorkspaceState,
    val actionError: String?,
    val mutating: Boolean,
    val agentsGuidance: String?,
    val terminalsGuidance: String?,
    val launchMessage: String?,
    val canRefresh: Boolean,
)

internal class AgentListViewModel(private val actions: AgentListActions) : ViewModel() {
    val uiState: StateFlow<AgentListUiState> = actions.agentListResult
        .map(AgentListResult::toUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, actions.agentListResult.value.toUiState())

    fun retry() = actions.retry()

    // Use the rendered snapshot rather than silently retargeting a tap after a poll.
    fun startAgent(shown: AgentListUiState, anchor: WorkspacePane) = actions.startAgent(shown.connection, anchor)

    fun selectPane(shown: AgentListUiState, target: PaneTarget): Boolean = actions.selectPane(shown.connection, target)

    fun closePane(target: ClosePaneTarget) = actions.closePane(target)
}

internal fun AgentListResult.toUiState(): AgentListUiState {
    val workspace = connection.snapshot?.workspace
    val sharedGuidance = when (workspace) {
        is Workspace.Ready -> "No agents or terminals found. Check the tmux session on the PC."
            .takeIf { workspace.panes.isEmpty() }
        Workspace.NoSession -> "Start a tmux session on the PC and run Pi."
        Workspace.MultipleSessions -> "Glowkin supports one tmux session at a time. Manage sessions on the PC."
        Workspace.Unavailable -> "Cannot read tmux. Check that tmux and a session are running on the PC."
        null -> if (connection.snapshot == null) {
            "No agent list. Open Settings → Connection to reconnect."
        } else {
            "This bridge does not report agents. Update the PC bridge to open Pi chat."
        }
    }
    val panes = (workspace as? Workspace.Ready)?.panes.orEmpty()
    return AgentListUiState(
        connection = connection,
        actionError = actionError,
        mutating = mutating,
        agentsGuidance = sharedGuidance ?: if (panes.none { it.mode != PaneMode.TERMINAL }) {
            "No agents found."
        } else {
            "Choose an agent to check for Pi chat."
        },
        terminalsGuidance = sharedGuidance ?: "No terminals found.".takeIf { panes.none { it.mode == PaneMode.TERMINAL } },
        launchMessage = when (connection.feedback.startAgentOutcome) {
            ChangeOutcome.APPLIED -> "Agent launch requested."
            ChangeOutcome.TARGET_UNAVAILABLE -> "Could not start an agent. Check the project and Pi on the PC."
            ChangeOutcome.REJECTED -> "The PC bridge rejected the launch. Check the bridge’s launch settings on the PC."
            ChangeOutcome.UNCERTAIN -> if (connection.needsReconciliation) {
                "Launch not confirmed. Wait for a fresh agent list and check the PC before trying again."
            } else {
                "Launch not confirmed. Check the agent list and the PC before trying again."
            }
            else -> null
        },
        canRefresh = workspace != null && !mutating,
    )
}
