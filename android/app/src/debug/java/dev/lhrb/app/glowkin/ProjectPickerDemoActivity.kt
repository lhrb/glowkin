package dev.lhrb.app.glowkin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentList
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListResult
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.toUiState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.PaneMode
import dev.lhrb.app.glowkin.features.connection.domain.SessionTarget
import dev.lhrb.app.glowkin.features.connection.domain.Snapshot
import dev.lhrb.app.glowkin.features.connection.domain.Workspace
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceFolder
import dev.lhrb.app.glowkin.features.connection.domain.WorkspacePane
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerViewModel
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.WithProjectPicker
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectLaunch
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import java.io.IOException

class ProjectPickerDemoActivity : ComponentActivity() {
    private val projectPickerViewModel: ProjectPickerViewModel by viewModels()
    private val bridge: DemoProjectBridge by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            GlowkinTheme {
                var inventory by remember { mutableStateOf(bridge.inventory()) }
                WithProjectPicker(
                    bridge = bridge,
                    viewModel = projectPickerViewModel,
                    onProjectOpened = { inventory = bridge.inventory() },
                ) { openProject ->
                    Scaffold(topBar = { TopAppBar(title = { Text("Project picker demo") }) }) { padding ->
                        AgentList(
                            uiState = AgentListResult(inventory).toUiState(),
                            listState = rememberLazyListState(),
                            onRefresh = { inventory = bridge.inventory() },
                            onSelectPane = {},
                            onStartAgent = {},
                            modifier = Modifier.padding(padding).consumeWindowInsets(padding),
                            onOpenProject = openProject,
                        )
                    }
                }
            }
        }
    }
}

internal class DemoProjectBridge : ViewModel(), ProjectBridge {
    private val launched = mutableListOf<String>()

    override suspend fun listFolders(folder: String): List<ProjectFolder> = when (folder) {
        "" -> listOf("sample-app", "notes", "unreadable", "rejected-launch", "uncertain-launch").map { ProjectFolder(it, it) }
        "sample-app" -> listOf(ProjectFolder("sample-app/tools", "tools"))
        "unreadable" -> throw IOException("Demo listing failure")
        else -> emptyList()
    }

    override suspend fun launch(folder: String): ProjectLaunch = when (folder) {
        "rejected-launch" -> ProjectLaunch.REJECTED
        "uncertain-launch" -> ProjectLaunch.UNCERTAIN
        else -> {
            launched += folder
            ProjectLaunch.ACCEPTED
        }
    }

    fun inventory() = ConnectionState(
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot(
            "demo",
            Workspace.Ready(
                SessionTarget("\$0", "demo"),
                "demo",
                launched.mapIndexed { index, folder ->
                    val name = folder.substringAfterLast('/').ifEmpty { "workspace" }
                    WorkspacePane("@$index", "Pi · $name", "%$index", WorkspaceFolder(folder, name), mode = PaneMode.PI)
                },
            ),
        ),
    )
}
