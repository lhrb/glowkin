package dev.lhrb.app.glowkin.features.workspace.domain

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint

enum class ClosePaneImpact { PANE, WINDOW, FINAL_PANE }

data class ClosePaneTarget(
    val endpoint: Endpoint,
    val pane: PaneTarget,
    val bridgeRevision: String,
    val instanceId: String?,
    val impact: ClosePaneImpact,
)

data class ClosePaneResult(val target: ClosePaneTarget, val outcome: ChangeOutcome)

internal val PiInstanceId = Regex("[0-9a-f]{32}")

fun WorkspaceState.closePaneTarget(row: WorkspacePane): ClosePaneTarget? {
    val endpoint = endpoint ?: return null
    val snapshot = snapshot ?: return null
    if (!snapshot.closePaneEnabled || needsReconciliation) return null
    val target = paneTarget(row) ?: return null
    val workspace = snapshot.workspace as? Workspace.Ready ?: return null
    val panes = workspace.panes
    // Pane IDs are unique across windows in tmux. An ambiguous row cannot authorize a close.
    if (panes.count { it.paneId == target.paneId } != 1) return null
    val instance = when (row.mode) {
        PaneMode.UNKNOWN -> return null
        PaneMode.TERMINAL -> null
        PaneMode.PI -> row.piInstanceId?.takeIf(PiInstanceId::matches) ?: return null
    }
    val impact = when {
        panes.size == 1 -> ClosePaneImpact.FINAL_PANE
        panes.any { it.windowId == row.windowId && it.paneId != row.paneId } -> ClosePaneImpact.PANE
        else -> ClosePaneImpact.WINDOW
    }
    return ClosePaneTarget(endpoint, target, snapshot.revision, instance, impact)
}
