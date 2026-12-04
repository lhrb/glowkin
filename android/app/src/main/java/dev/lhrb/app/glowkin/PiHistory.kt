package dev.lhrb.app.glowkin

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.domain.PiHistory
import dev.lhrb.app.glowkin.features.connection.domain.PiHistoryNavigationState
import dev.lhrb.app.glowkin.features.connection.domain.PiHistoryNotice
import dev.lhrb.app.glowkin.features.connection.domain.PiHistorySnapshot

internal enum class PiPaneTab { CHAT, HISTORY, CHANGES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PiPaneTabs(
    tab: PiPaneTab,
    count: Int?,
    canOpenChanges: Boolean = true,
    canOpenHistory: Boolean = true,
    onSelect: (PiPaneTab) -> Unit,
) {
    PrimaryTabRow(selectedTabIndex = tab.ordinal) {
        Tab(tab == PiPaneTab.CHAT, onClick = { onSelect(PiPaneTab.CHAT) }, text = { Text("Chat") })
        Tab(tab == PiPaneTab.HISTORY, onClick = { onSelect(PiPaneTab.HISTORY) }, enabled = canOpenHistory,
            text = { Text("History") })
        Tab(tab == PiPaneTab.CHANGES, onClick = { onSelect(PiPaneTab.CHANGES) }, enabled = canOpenChanges,
            text = { Text(count?.let { "Changes · $it" } ?: "Changes") })
    }
}

@Composable
internal fun LivePiHistory(
    history: PiHistory?,
    live: Boolean,
    exited: Boolean,
    inputEnabled: Boolean,
    canContinue: Boolean,
    onRefresh: () -> Unit,
    onContinue: (PiHistorySnapshot, String, Boolean) -> Unit,
    modifier: Modifier,
) {
    val snapshot = history?.snapshot?.takeIf { live }
    val checking = history?.operationId != null
    val reading = history?.reading == true
    val pendingElsewhere = snapshot?.navigation?.state == PiHistoryNavigationState.PENDING
    val canMove = snapshot != null && canContinue && !reading && !checking && !pendingElsewhere
    val notice = when {
        exited || history?.notice == PiHistoryNotice.EXITED -> "Pi exited. Open another conversation from Agents."
        !live -> "History unavailable. Reconnect to the same Pi conversation."
        reading && checking -> "Waiting for Pi to confirm the new history point…"
        reading -> "Reading history…"
        history?.notice != null -> history.notice.message(checking)
        pendingElsewhere -> "Pi is changing the history point. Refresh to check again."
        snapshot == null -> null
        !inputEnabled -> "History is read-only. Continuing requires pane input on the bridge."
        !canContinue && snapshot.nodes.any { it.id != snapshot.currentId } ->
            "To continue, wait for Pi to be idle and clear the shared draft in Chat."
        else -> null
    }
    Column(modifier) {
        if (reading && live) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (notice != null) {
            Text(notice, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
        }
        if (live && !reading && history?.notice != PiHistoryNotice.EXITED) {
            TextButton(onClick = onRefresh, modifier = Modifier.padding(horizontal = 4.dp)) {
                Text(if (checking) "Check again" else "Refresh history")
            }
        }
        if (snapshot != null) key(snapshot.revision) {
            PiTree(snapshot.nodes, snapshot.currentId,
                onContinue = if (canMove) { id, summarize -> onContinue(snapshot, id, summarize) } else null,
                modifier = Modifier.weight(1f))
        }
    }
}

private fun PiHistoryNotice.message(checking: Boolean): String? = when (this) {
    PiHistoryNotice.DISABLED -> "History or pane input is disabled on the PC bridge."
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
