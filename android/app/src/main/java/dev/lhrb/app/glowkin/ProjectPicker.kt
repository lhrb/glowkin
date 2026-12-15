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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerUiState
import dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android.ProjectPickerViewModel
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.ui.theme.PlexMono

@Composable
internal fun WithProjectPicker(
    bridge: ProjectBridge?,
    viewModel: ProjectPickerViewModel,
    onProjectOpened: () -> Unit = {},
    content: @Composable (openProject: (() -> Unit)?) -> Unit,
) {
    var visibleSession by rememberSaveable { mutableStateOf<String?>(null) }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    SideEffect { viewModel.setBridge(bridge) }
    DisposableEffect(viewModel) {
        onDispose { viewModel.setBridge(null) }
    }

    LaunchedEffect(visibleSession, state?.opened) {
        val id = visibleSession ?: return@LaunchedEffect
        if (viewModel.consumeOpened(id)) {
            visibleSession = null
            onProjectOpened()
        } else if (viewModel.uiState.value?.sessionId != id) {
            // Process recreation can restore visibility, but never a picker action.
            visibleSession = null
        }
    }

    content(bridge?.let { current ->
        { viewModel.start(current)?.let { visibleSession = it } }
    })
    val shown = state?.takeIf { it.sessionId == visibleSession && !it.opened } ?: return
    key(shown.sessionId) {
        ProjectPickerDialog(
            state = shown,
            onBack = {
                if (!shown.available || shown.path.isEmpty()) {
                    if (viewModel.dismiss(shown)) visibleSession = null
                } else viewModel.up(shown)
            },
            onOpen = { viewModel.open(shown) },
            onRetry = { viewModel.retry(shown) },
            onEnter = { viewModel.enter(shown, it) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectPickerDialog(
    state: ProjectPickerUiState,
    onBack: () -> Unit,
    onOpen: () -> Unit,
    onRetry: () -> Unit,
    onEnter: (ProjectFolder) -> Unit,
) {
    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text("Open project") },
                    navigationIcon = {
                        IconButton(onClick = onBack, enabled = !state.launching) {
                            val label = if (!state.available || state.path.isEmpty()) "Back to agents" else "Parent folder"
                            Icon(painterResource(R.drawable.ic_back), contentDescription = label)
                        }
                    },
                )
            },
            bottomBar = {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Button(
                        onClick = onOpen,
                        enabled = state.canOpen,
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
                        if (!state.available) Text("Project browsing is unavailable.")
                        if (state.canRetryLoad) TextButton(onClick = onRetry) { Text("Retry") }
                        if (state.showEmpty) {
                            Text("No subfolders.", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                items(state.children, key = { it.id }) { folder ->
                    ListItem(
                        headlineContent = { Text(folder.name) },
                        modifier = Modifier.clickable(enabled = state.canEnter) { onEnter(folder) },
                    )
                }
            }
        }
    }
}
