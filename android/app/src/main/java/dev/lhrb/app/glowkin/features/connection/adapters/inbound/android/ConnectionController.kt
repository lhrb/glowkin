package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsActions
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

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

internal interface BridgeConnectionPort {
    fun replaceEndpoint(persist: () -> Endpoint)
    fun retry()
    fun disconnect()
}

internal class ConnectionController(
    private val store: EndpointStorePort,
    private val bridge: BridgeConnectionPort,
) : BridgeSettingsActions {
    private val _bridgeStatus = MutableStateFlow(BridgeStatus())
    override val bridgeStatus = _bridgeStatus.asStateFlow()

    fun loadEndpoint(): Endpoint? = store.load()

    override fun replace(endpoint: Endpoint) = bridge.replaceEndpoint {
        Endpoint.parse(endpoint.host, endpoint.port).also(store::save)
    }

    override fun retry() = bridge.retry()

    override fun disconnect() = bridge.disconnect()

    fun updateStatus(status: BridgeStatus, wanted: Boolean, paneBound: Boolean) {
        _bridgeStatus.value = status.copy(recovering = when {
            !wanted -> true
            status.status == ConnectionStatus.CONNECTED -> false
            status.failure != null && !paneBound -> true
            else -> _bridgeStatus.value.recovering
        })
    }
}
