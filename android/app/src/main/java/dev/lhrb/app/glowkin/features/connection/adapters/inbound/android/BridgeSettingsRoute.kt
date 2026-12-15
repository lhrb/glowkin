package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.AppHeader
import dev.lhrb.app.glowkin.ConnectionScreen
import dev.lhrb.app.glowkin.DestinationScaffold

@Composable
internal fun BridgeSettingsRoute(
    viewModel: BridgeSettingsViewModel,
    onBack: (() -> Unit)?,
    onReconnect: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(state.reconnectConfirmed) {
        if (state.reconnectConfirmed) onReconnect()
    }
    DestinationScaffold(topBar = { AppHeader("PC bridge", onBack.takeIf { state.canLeave }) }) { modifier ->
        ConnectionScreen(
            state = state,
            onReplace = viewModel::replace,
            onRetry = viewModel::retry,
            onDisconnect = viewModel::disconnect,
            modifier = modifier,
        )
    }
}
