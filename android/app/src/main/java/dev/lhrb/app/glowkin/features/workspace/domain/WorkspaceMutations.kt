package dev.lhrb.app.glowkin.features.workspace.domain

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint

internal interface WorkspaceBridge : WorkspaceWriteGate {
    val state: WorkspaceState
}

/** Validation and feedback run at admission/completion, under the bridge's session lock. */
internal interface WorkspaceWriteGate {
    fun admitWrite(
        onRefused: (WorkspaceState, ChangeOutcome) -> WorkspaceFeedback = { state, _ -> state.feedback },
        onCompleted: (WorkspaceState, ChangeOutcome) -> WorkspaceFeedback = { state, _ -> state.feedback },
        prepare: (WorkspaceState) -> (() -> ChangeOutcome)?,
    ): ChangeOutcome
}

internal fun WorkspaceWriteGate.startAgent(
    shown: WorkspaceState,
    anchor: WorkspacePane,
    send: (Endpoint, PaneTarget) -> ChangeOutcome,
): ChangeOutcome {
    val endpoint = shown.endpoint ?: return ChangeOutcome.NOT_CONNECTED
    val target = shown.startAgentTarget(anchor) ?: return ChangeOutcome.TARGET_UNAVAILABLE
    return launch { current ->
        val pane = (current.snapshot?.workspace as? Workspace.Ready)?.findPane(target)
        if (current.endpoint == endpoint && current.snapshot?.revision == shown.snapshot?.revision &&
            pane != null && pane.folder == anchor.folder && current.startAgentTarget(pane) == target) {
            { send(endpoint, target) }
        } else null
    }
}

internal fun WorkspaceWriteGate.openProject(target: ProjectTarget, send: () -> ChangeOutcome): ChangeOutcome =
    launch { current -> send.takeIf { target.isAvailable(current) } }

private fun WorkspaceWriteGate.launch(prepare: (WorkspaceState) -> (() -> ChangeOutcome)?): ChangeOutcome =
    admitWrite(
        onRefused = { state, outcome ->
            if (outcome == ChangeOutcome.TARGET_UNAVAILABLE) state.feedback.copy(startAgentOutcome = outcome)
            else state.feedback
        },
        onCompleted = { state, outcome ->
            when (outcome) {
                ChangeOutcome.APPLIED, ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED, ChangeOutcome.UNCERTAIN ->
                    state.feedback.copy(startAgentOutcome = outcome, changeOutcome = null)
                else -> state.feedback
            }
        },
        prepare = prepare,
    )

internal fun WorkspaceWriteGate.closePane(target: ClosePaneTarget, send: (ClosePaneTarget) -> ChangeOutcome): ChangeOutcome =
    admitWrite(
        onRefused = { state, outcome ->
            if (state.endpoint == target.endpoint &&
                !(state.needsReconciliation && state.feedback.closePaneResult?.outcome == ChangeOutcome.UNCERTAIN)) {
                state.feedback.copy(closePaneResult = ClosePaneResult(target, outcome))
            } else state.feedback
        },
        onCompleted = { state, outcome -> state.feedback.copy(closePaneResult = ClosePaneResult(target, outcome)) },
    ) { current ->
        val row = current.readablePane(target.pane)
        if (row != null && current.closePaneTarget(row) == target) {
            { if (target.impact == ClosePaneImpact.FINAL_PANE) ChangeOutcome.LAST_PANE else send(target) }
        } else null
    }

internal fun WorkspaceWriteGate.attemptChange(send: () -> ChangeOutcome): ChangeOutcome =
    admitWrite(onCompleted = { state, outcome ->
        when (outcome) {
            ChangeOutcome.UNCERTAIN -> state.feedback.copy(changeOutcome = outcome)
            ChangeOutcome.APPLIED, ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED ->
                state.feedback.copy(changeOutcome = null)
            else -> state.feedback
        }
    }) { send }
