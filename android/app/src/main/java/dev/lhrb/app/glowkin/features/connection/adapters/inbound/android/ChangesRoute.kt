package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.ChangesContent

@Composable
internal fun ChangesRoute(
    viewModel: ChangesViewModel,
    selectionKey: Any,
    instanceId: String?,
    diffReset: Int,
    modifier: Modifier,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown.takeIf { it.selectionKey === selectionKey && it.instanceId == instanceId } ?: ChangesUiState()
    val view = LocalView.current
    var selectedPath by remember(selectionKey, instanceId, state.target, state.snapshot, diffReset) { mutableStateOf<String?>(null) }
    BackHandler(enabled = selectedPath != null) { selectedPath = null }
    LaunchedEffect(selectionKey, state.target, state.needsRead) {
        if (state.needsRead) viewModel.open(state)
    }

    ChangesContent(
        state = state,
        selectedPath = selectedPath,
        onSelectFile = { selectedPath = it },
        onSelectPaths = { viewModel.selectPaths(state, it) },
        onMessage = { viewModel.editMessage(state, it) },
        onRefresh = { viewModel.refresh(state) },
        onCommit = {
            SoftwareKeyboardControllerCompat(view).hide()
            viewModel.commit(state)
        },
        modifier = modifier,
    )
}
