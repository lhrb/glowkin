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
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.HistoryUiState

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
internal fun HistoryContent(
    state: HistoryUiState,
    onRefresh: () -> Unit,
    onContinue: (String, Boolean) -> Unit,
    modifier: Modifier,
) {
    Column(modifier) {
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.notice?.let { notice ->
            Text(notice, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
        }
        state.refreshLabel?.let { label ->
            TextButton(onClick = onRefresh, modifier = Modifier.padding(horizontal = 4.dp)) {
                Text(label)
            }
        }
        state.snapshot?.let { snapshot ->
            key(snapshot.revision) {
                PiTree(snapshot.nodes, snapshot.currentId,
                    onContinue = onContinue.takeIf { state.canContinue },
                    modifier = Modifier.weight(1f))
            }
        }
    }
}
