package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.HistoryContent

@Composable
internal fun HistoryRoute(
    viewModel: HistoryViewModel,
    selectionKey: Any,
    instanceId: String?,
    visible: Boolean,
    onContinued: () -> Unit,
    modifier: Modifier,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown.takeIf { it.selectionKey === selectionKey && it.instanceId == instanceId }
    LaunchedEffect(visible, selectionKey, state?.target, state?.continuation) {
        if (state?.continuation != null) {
            // If the user already left History, don't change their tab or bounce them on reopening.
            if (viewModel.acknowledgeContinuation(state) && visible) onContinued()
        } else if (visible && state != null) {
            viewModel.open(state)
        }
    }
    if (visible) {
        HistoryContent(
            state = state ?: HistoryUiState(loading = true, notice = "Reading history…"),
            onRefresh = { if (state != null) viewModel.refresh(state) },
            onContinue = { id, summarize -> if (state != null) viewModel.continueFrom(state, id, summarize) },
            modifier = modifier,
        )
    }
}
