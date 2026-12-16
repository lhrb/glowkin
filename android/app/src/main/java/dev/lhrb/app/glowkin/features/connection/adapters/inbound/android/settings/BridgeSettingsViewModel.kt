package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

internal data class BridgeStatus(
    val endpoint: Endpoint? = null,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val revision: String? = null,
    val stale: Boolean = false,
    val failure: ConnectionError? = null,
    val error: String? = null,
    val uncertainMessage: String? = null,
    val busy: Boolean = false,
    val recovering: Boolean = true,
)

internal interface BridgeSettingsActions {
    val bridgeStatus: StateFlow<BridgeStatus>
    // Replace and retry invalidate the last connection synchronously before scheduling I/O.
    fun replace(endpoint: Endpoint)
    fun retry()
    fun disconnect()
}

internal data class BridgeSettingsUiState(
    val endpoint: Endpoint?,
    val statusText: String,
    val error: String?,
    val uncertainMessage: String?,
    val canRetry: Boolean,
    val revision: String?,
    val stale: Boolean,
    val showRecoveryGate: Boolean,
    val canLeave: Boolean,
    val reconnectConfirmed: Boolean,
)

internal class BridgeSettingsViewModel(
    private val actions: BridgeSettingsActions,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val requested = savedState.getStateFlow<String?>(REQUESTED_ENDPOINT, null)
    val uiState: StateFlow<BridgeSettingsUiState> = actions.bridgeStatus
        .combine(requested, BridgeStatus::toSettingsUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, latest())

    fun replace(host: String, port: Int) {
        val endpoint = Endpoint.parse(host, port)
        actions.replace(endpoint)
        savedState[REQUESTED_ENDPOINT] = endpoint.settingsKey
    }

    fun retry() {
        val result = actions.bridgeStatus.value
        val endpoint = result.endpoint ?: return
        if (result.busy) return
        actions.retry()
        savedState[REQUESTED_ENDPOINT] = endpoint.settingsKey
    }

    fun disconnect() {
        actions.disconnect()
        savedState.set<String?>(REQUESTED_ENDPOINT, null)
    }

    fun isRecoveryGated(): Boolean = actions.bridgeStatus.value.recovering || requested.value != null

    // Recheck the latest result before navigation: it may have changed since the UI drew Connected.
    fun leaveSettings(requireConfirmation: Boolean = false): Boolean {
        val current = latest()
        if (!current.canLeave || (requireConfirmation && !current.reconnectConfirmed)) return false
        savedState.set<String?>(REQUESTED_ENDPOINT, null)
        return true
    }

    private fun latest() = actions.bridgeStatus.value.toSettingsUiState(requested.value)

    private companion object {
        const val REQUESTED_ENDPOINT = "requestedBridgeEndpoint"
    }
}

private val Endpoint.settingsKey: String get() = "$host:$port"

private fun BridgeStatus.toSettingsUiState(requested: String?): BridgeSettingsUiState {
    val connected = status == ConnectionStatus.CONNECTED
    val confirmed = requested != null && connected && !stale && endpoint?.settingsKey == requested
    return BridgeSettingsUiState(
        endpoint = endpoint,
        statusText = when (status) {
            ConnectionStatus.CONNECTING -> "Connecting…"
            ConnectionStatus.CONNECTED -> "Connected"
            ConnectionStatus.DISCONNECTED -> "Disconnected"
        },
        error = error ?: when (failure) {
            ConnectionError.UNREACHABLE -> "Cannot reach the bridge. Check its address and port, PC server, firewall, and WLAN or Tailscale connection; then retry."
            ConnectionError.PROTOCOL -> "This endpoint is not a compatible v1 bridge. Check the port and update or restart the PC bridge; then retry."
            null -> null
        },
        uncertainMessage = uncertainMessage,
        canRetry = endpoint != null && !busy,
        revision = revision,
        stale = stale,
        showRecoveryGate = recovering || requested != null,
        canLeave = if (requested == null) connected else confirmed,
        reconnectConfirmed = confirmed,
    )
}
