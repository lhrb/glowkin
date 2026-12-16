package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable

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
