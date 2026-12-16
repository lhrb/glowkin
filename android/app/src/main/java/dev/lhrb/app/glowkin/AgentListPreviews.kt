package dev.lhrb.app.glowkin

import android.content.res.Configuration
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.AgentListResult
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.toUiState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.PaneActivity
import dev.lhrb.app.glowkin.features.connection.domain.PaneMode
import dev.lhrb.app.glowkin.features.connection.domain.SessionTarget
import dev.lhrb.app.glowkin.features.connection.domain.Snapshot
import dev.lhrb.app.glowkin.features.connection.domain.Workspace
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceFolder
import dev.lhrb.app.glowkin.features.connection.domain.WorkspacePane
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

@Preview(name = "Agent indicators · light", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Agent indicators · dark", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Preview(name = "Agent indicators · large text", widthDp = 320, heightDp = 740, fontScale = 1.4f)
@Composable
private fun AgentListIndicatorsPreview() = AgentListPreview(previewInventory)

@Preview(name = "Expanded projects · Start agent", widthDp = 390, heightDp = 740)
@Composable
private fun AgentListNewAgentPreview() = AgentListPreview(
    previewInventory.copy(
        endpoint = Endpoint.parse("localhost", 8080),
        snapshot = previewInventory.snapshot!!.copy(startAgentEnabled = true),
    ),
)

@Preview(name = "Workspace · Terminals tab", widthDp = 390, heightDp = 740)
@Preview(name = "Workspace · Terminals tab, large text", widthDp = 320, heightDp = 740, fontScale = 1.4f)
@Composable
private fun AgentListTerminalsPreview() {
    val project = WorkspaceFolder("0", "website-redesign")
    AgentListPreview(
        ConnectionState(
            endpoint = Endpoint.parse("localhost", 8080),
            status = ConnectionStatus.CONNECTED,
            snapshot = Snapshot(
                "preview",
                Workspace.Ready(
                    SessionTarget("\$0", "preview-session"),
                    "workbench",
                    listOf(
                        WorkspacePane("@1", "Build Agent", "%1", project, mode = PaneMode.PI),
                        WorkspacePane(
                            "@1", "Build Agent", "%2", project,
                            activity = PaneActivity.IDLE,
                            mode = PaneMode.TERMINAL,
                            topic = "Prepare the deployment",
                            workingDirectory = "/home/dev/workspaces/website-redesign/deployment/staging-overrides",
                        ),
                        WorkspacePane("@1", null, "%3", project, mode = PaneMode.TERMINAL, eligible = false),
                    ),
                ),
                startAgentEnabled = true,
            ),
        ),
        initialTab = AgentListTab.TERMINALS,
    )
}

@Preview(name = "Refreshing stale inventory · large text", widthDp = 320, heightDp = 740, fontScale = 1.4f)
@Composable
private fun AgentListStalePreview() = AgentListPreview(
    previewInventory.copy(status = ConnectionStatus.CONNECTING, stale = true),
    mutating = true,
)

@Preview(name = "No tmux session", widthDp = 390, heightDp = 500)
@Composable
private fun AgentListRecoveryPreview() = AgentListPreview(
    ConnectionState(status = ConnectionStatus.CONNECTED, snapshot = Snapshot("preview", Workspace.NoSession)),
)

@Composable
private fun AgentListPreview(
    state: ConnectionState,
    mutating: Boolean = false,
    initialTab: AgentListTab = AgentListTab.AGENTS,
) {
    GlowkinTheme {
        Scaffold(topBar = { AgentListHeader(onConnection = {}) }) { padding ->
            AgentList(
                uiState = AgentListResult(state, mutating = mutating).toUiState(),
                listState = rememberLazyListState(),
                onRefresh = {},
                onSelectPane = {},
                onStartAgent = {},
                modifier = Modifier.padding(padding).consumeWindowInsets(padding),
                initialTab = initialTab,
                onOpenProject = {},
                onResumeSavedChat = {},
            )
        }
    }
}

private val previewInventory = ConnectionState(
    status = ConnectionStatus.CONNECTED,
    snapshot = Snapshot(
        "preview",
        Workspace.Ready(
            SessionTarget("\$0", "preview-session"),
            "workbench",
            listOf(
                WorkspacePane(
                    "@1", "Build Agent", "%1", WorkspaceFolder("0", "website-redesign"),
                    activity = PaneActivity.DONE,
                    unread = true,
                    mode = PaneMode.PI,
                    topic = "Investigate why the Android build intermittently fails after dependency updates",
                ),
                WorkspacePane(
                    "@2", "UI Agent", "%2", WorkspaceFolder("0", "website-redesign"),
                    activity = PaneActivity.BUSY,
                    mode = PaneMode.PI,
                    topic = "Polish the settings screen",
                ),
                WorkspacePane(
                    "@3", "QA Agent", "%3", WorkspaceFolder("0", "website-redesign"),
                    activity = PaneActivity.IDLE,
                    mode = PaneMode.PI,
                ),
                WorkspacePane(
                    "@4", "Build Agent", "%4", WorkspaceFolder("1", "cli-refactor"),
                    activity = PaneActivity.NEEDS_INPUT,
                    mode = PaneMode.PI,
                    topic = "Choose an output format for the CLI",
                ),
                WorkspacePane(
                    "@5", "Docs Agent", "%5", WorkspaceFolder("1", "cli-refactor"),
                    activity = PaneActivity.PERMISSION,
                    mode = PaneMode.PI,
                    topic = "Regenerate the command reference",
                ),
                WorkspacePane(
                    "@6", "Research Agent", "%6", WorkspaceFolder("2", "mobile-sync"),
                    activity = PaneActivity.DONE,
                    mode = PaneMode.PI,
                ),
                WorkspacePane("@7", null, "%7", eligible = false),
            ),
        ),
    ),
)
