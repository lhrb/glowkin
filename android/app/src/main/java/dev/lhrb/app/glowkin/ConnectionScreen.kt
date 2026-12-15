package dev.lhrb.app.glowkin

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.InvalidEndpoint
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata

internal val ConnectionState.uncertainMessage: String?
    get() = "The Pi draft may have changed. Check it on the PC.".takeIf { changeOutcome == ChangeOutcome.UNCERTAIN }

@Composable
internal fun ConnectionScreen(
    state: ConnectionState,
    storageError: String?,
    mutating: Boolean,
    onReplace: (String, Int) -> Unit,
    onRetry: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier,
) {
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("8787") }
    var inputError by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.endpoint) {
        state.endpoint?.let { host = it.host; port = it.port.toString() }
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(when (state.status) {
            ConnectionStatus.CONNECTING -> "Connecting…"
            ConnectionStatus.CONNECTED -> "Connected"
            ConnectionStatus.DISCONNECTED -> "Disconnected"
        }, style = MaterialTheme.typography.titleMedium, fontFamily = PlexMono)
        state.endpoint?.let {
            Text("Saved endpoint: ${it.host} · port ${it.port}", style = MaterialTheme.typography.terminalMetadata)
        }
        val error = inputError ?: storageError ?: when (state.error) {
            ConnectionError.UNREACHABLE -> "Cannot reach the bridge. Check its address and port, PC server, firewall, and WLAN or Tailscale connection; then retry."
            ConnectionError.PROTOCOL -> "This endpoint is not a compatible v1 bridge. Check the port and update or restart the PC bridge; then retry."
            null -> null
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.uncertainMessage?.let { Text(it) }
        val addressStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = PlexMono)
        OutlinedTextField(
            host, { host = it; inputError = null },
            label = { Text("Hostname or IP address") },
            textStyle = addressStyle,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            port, { port = it; inputError = null },
            label = { Text("Port") },
            textStyle = addressStyle,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            try {
                onReplace(host, port.toIntOrNull() ?: throw InvalidEndpoint())
                inputError = null
            } catch (failure: InvalidEndpoint) { inputError = failure.message }
        }) { Text(if (state.endpoint == null) "Save and connect" else "Replace and connect") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRetry, enabled = state.endpoint != null && !mutating) { Text("Retry") }
            OutlinedButton(onClick = onDisconnect, enabled = state.endpoint != null) { Text("Disconnect") }
        }
        state.snapshot?.let {
            Text(if (state.stale) "Stale snapshot — not current PC state" else "Current bridge snapshot",
                style = MaterialTheme.typography.terminalMetadata)
            Text("Bridge revision: ${it.revision}", style = MaterialTheme.typography.terminalMetadata)
        }
        Text("Disconnection does not stop PC work or confirm whether a send succeeded.")
        Text("Use trusted networks only. The unauthenticated bridge lets any reachable peer read chat, drafts, and terminal output. Enabling input also allows PC control. Restrict access with firewall or Tailscale policy; never expose publicly.")
    }
}
