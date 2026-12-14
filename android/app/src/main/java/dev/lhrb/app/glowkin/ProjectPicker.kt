package dev.lhrb.app.glowkin

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectPicker
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import kotlinx.coroutines.launch

@Composable
internal fun WithProjectPicker(
    bridge: ProjectBridge?,
    onProjectOpened: () -> Unit = {},
    content: @Composable (openProject: (() -> Unit)?) -> Unit,
) {
    // Keep an open picker bound to the bridge it started on, including while it shows an uncertain result.
    var openedBridge by remember { mutableStateOf<ProjectBridge?>(null) }
    content(bridge?.let { { openedBridge = it } })
    openedBridge?.let { opened ->
        ProjectPickerDialog(
            picker = remember(opened) { ProjectPicker(opened) },
            available = opened === bridge,
            onClose = { openedBridge = null },
            onOpened = {
                openedBridge = null
                onProjectOpened()
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectPickerDialog(picker: ProjectPicker, available: Boolean, onClose: () -> Unit, onOpened: () -> Unit) {
    val state by picker.state.collectAsState()
    val scope = rememberCoroutineScope()
    val goBack: () -> Unit = {
        val current = picker.state.value
        if (!current.launching) {
            if (!available || current.path.isEmpty()) onClose() else scope.launch { picker.up() }
        }
    }
    LaunchedEffect(picker) { picker.load() }
    Dialog(
        onDismissRequest = goBack,
        properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text("Open project") },
                    navigationIcon = {
                        IconButton(onClick = goBack, enabled = !state.launching) {
                            val label = if (!available || state.path.isEmpty()) "Back to agents" else "Parent folder"
                            Icon(painterResource(R.drawable.ic_back), contentDescription = label)
                        }
                    },
                )
            },
            bottomBar = {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Button(
                        onClick = { scope.launch { if (picker.open()) onOpened() } },
                        enabled = available && state.canOpen,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (state.launching) "Opening…" else "Open")
                    }
                }
            },
        ) { padding ->
            val listState = key(state.path) { rememberLazyListState() }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val path = state.path.joinToString(separator = "") { "/${it.name}" }
                        Text("~/workspace$path", style = MaterialTheme.typography.bodyMedium, fontFamily = PlexMono)
                        if (state.loading || state.launching) LinearProgressIndicator(Modifier.fillMaxWidth())
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        if (!available) Text("Project browsing is unavailable.")
                        if (available && state.canRetryLoad) TextButton(onClick = { scope.launch { picker.load() } }) { Text("Retry") }
                        if (available && state.canOpen && state.children.isEmpty() && state.error == null) {
                            Text("No subfolders.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                items(state.children, key = { it.id }) { folder ->
                    ListItem(
                        headlineContent = { Text(folder.name) },
                        modifier = Modifier.clickable(enabled = available && !state.loading && !state.launching) {
                            scope.launch { picker.enter(folder) }
                        },
                    )
                }
            }
        }
    }
}
