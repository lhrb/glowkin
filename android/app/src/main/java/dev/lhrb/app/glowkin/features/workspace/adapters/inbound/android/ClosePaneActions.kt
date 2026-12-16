package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.workspace.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneImpact
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.WorkspaceState

internal data class ClosePaneConfirmation(val target: ClosePaneTarget, val label: String)

@Composable
internal fun ClosePaneMenuItem(label: String, target: ClosePaneTarget, busy: Boolean, onRequest: () -> Unit) {
    val finalPane = target.impact == ClosePaneImpact.FINAL_PANE
    DropdownMenuItem(
        text = { Text(label) },
        enabled = !finalPane && !busy,
        onClick = onRequest,
    )
    if (finalPane) Text(
        LastPaneMessage,
        modifier = Modifier.widthIn(max = 240.dp).padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun ClosePaneDialog(
    confirmation: ClosePaneConfirmation,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Close?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Close “${confirmation.label}” and stop work running in this pane?")
                if (confirmation.target.impact == ClosePaneImpact.WINDOW) {
                    Text("This is the only pane in its window. Closing it also closes the window.")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = { TextButton(enabled = !busy, onClick = onConfirm) { Text("Close") } },
    )
}

@Composable
internal fun ClosePaneNotice(state: WorkspaceState, modifier: Modifier = Modifier) {
    ClosePaneNotice(state.closePaneMessage, modifier)
}

@Composable
internal fun ClosePaneNotice(message: String?, modifier: Modifier) {
    message?.let { Text(it, modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

internal val WorkspaceState.closePaneMessage: String?
    get() = when (feedback.closePaneResult?.outcome) {
        ChangeOutcome.APPLIED -> "Pane closed."
        ChangeOutcome.TARGET_UNAVAILABLE -> "Pane not closed. The target may have changed, or the bridge could not close it safely. Check the refreshed list and the PC."
        ChangeOutcome.LAST_PANE -> LastPaneMessage
        ChangeOutcome.REJECTED -> "The PC bridge rejected the close. Check its close-pane setting."
        ChangeOutcome.UNCERTAIN -> if (needsReconciliation) {
            "Close not confirmed. Wait for a fresh pane list and check the PC before trying again."
        } else {
            "Close not confirmed. Check the pane list and the PC before trying again."
        }
        ChangeOutcome.RECONCILIATION_REQUIRED, ChangeOutcome.NOT_CONNECTED ->
            "Close not sent. Wait for a fresh pane list before trying again."
        null -> null
    }

private const val LastPaneMessage = "The last pane in the tmux session cannot be closed from Glowkin."
