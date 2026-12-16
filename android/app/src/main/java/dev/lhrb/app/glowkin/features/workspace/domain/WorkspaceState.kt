package dev.lhrb.app.glowkin.features.workspace.domain

import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint

data class Snapshot(
    val revision: String,
    val workspace: Workspace? = null,
    val startAgentEnabled: Boolean = false,
    val terminalInputEnabled: Boolean = false,
    val openProjectEnabled: Boolean = false,
    val closePaneEnabled: Boolean = false,
    val resumeSavedChat: Boolean = false,
)

sealed interface Workspace {
    data class Ready(val target: SessionTarget, val name: String, val panes: List<WorkspacePane>) : Workspace {
        fun findPane(target: PaneTarget): WorkspacePane? = if (this.target == target.session) {
            panes.singleOrNull { it.windowId == target.windowId && it.paneId == target.paneId }
        } else null
    }
    data object NoSession : Workspace
    data object MultipleSessions : Workspace
    data object Unavailable : Workspace
}

data class SessionTarget(val id: String, val generation: String)
internal data class ProjectTarget(val endpoint: Endpoint, val session: SessionTarget, val revision: String) {
    fun isAvailable(state: WorkspaceState): Boolean =
        state.status == ConnectionStatus.CONNECTED && !state.stale && !state.needsReconciliation &&
            state.snapshot?.openProjectEnabled == true && from(state) == this

    companion object {
        fun from(state: WorkspaceState): ProjectTarget? {
            val endpoint = state.endpoint ?: return null
            val snapshot = state.snapshot ?: return null
            val workspace = snapshot.workspace as? Workspace.Ready ?: return null
            return ProjectTarget(endpoint, workspace.target, snapshot.revision)
        }
    }
}

data class WorkspacePane(
    val windowId: String,
    val name: String?,
    val paneId: String,
    val folder: WorkspaceFolder? = null,
    val activity: PaneActivity? = null,
    val unread: Boolean = false,
    val mode: PaneMode = PaneMode.UNKNOWN,
    val topic: String? = null,
    val eligible: Boolean = true,
    val workingDirectory: String? = null,
    val piInstanceId: String? = null,
)
enum class PaneMode { UNKNOWN, TERMINAL, PI }
enum class PaneActivity { BUSY, IDLE, DONE, NEEDS_INPUT, PERMISSION }
data class WorkspaceFolder(val key: String, val name: String)
data class PaneTarget(val session: SessionTarget, val windowId: String, val paneId: String)

enum class ChangeOutcome { APPLIED, TARGET_UNAVAILABLE, REJECTED, LAST_PANE, UNCERTAIN, RECONCILIATION_REQUIRED, NOT_CONNECTED }

data class WorkspaceState(
    val endpoint: Endpoint? = null,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val snapshot: Snapshot? = null,
    val stale: Boolean = false,
    val error: ConnectionError? = null,
    val needsReconciliation: Boolean = false,
    val feedback: WorkspaceFeedback = WorkspaceFeedback(),
) {
    fun paneTarget(pane: WorkspacePane): PaneTarget? {
        val workspace = snapshot?.workspace as? Workspace.Ready ?: return null
        val target = PaneTarget(workspace.target, pane.windowId, pane.paneId)
        return target.takeIf { readablePane(it) == pane }
    }

    fun chatTarget(pane: WorkspacePane): PaneTarget? =
        if (pane.mode == PaneMode.TERMINAL) null else paneTarget(pane)

    fun startAgentTarget(pane: WorkspacePane): PaneTarget? {
        if (endpoint == null || snapshot?.startAgentEnabled != true || needsReconciliation || pane.folder == null) return null
        return paneTarget(pane)
    }

    fun readablePane(target: PaneTarget): WorkspacePane? {
        if (status != ConnectionStatus.CONNECTED || stale) return null
        return (snapshot?.workspace as? Workspace.Ready)?.findPane(target)?.takeIf { it.eligible }
    }

    fun canRead(target: PaneTarget): Boolean = readablePane(target) != null
}

data class WorkspaceFeedback(
    val changeOutcome: ChangeOutcome? = null,
    val startAgentOutcome: ChangeOutcome? = null,
    val closePaneResult: ClosePaneResult? = null,
)
