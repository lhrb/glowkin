package dev.lhrb.app.glowkin.bridge

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.BridgeStatus
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspaceCoordinator
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.uncertainMessage
import dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http.HttpSnapshotTransport
import javax.inject.Inject

// Rotation retains the runtime and pane binding. Neither retains an Activity.
@HiltViewModel
internal class BridgeViewModel @Inject constructor(
    private val runtime: BridgeRuntime,
    store: EndpointStorePort,
    transport: HttpSnapshotTransport,
) : ViewModel() {
    val connection = ConnectionController(store, runtime)
    val workspace = WorkspaceCoordinator(transport, runtime, connection::retry) { state, error, busy, paneBound ->
        connection.updateStatus(
            BridgeStatus(
                endpoint = state.endpoint,
                status = state.status,
                revision = state.snapshot?.revision,
                stale = state.stale,
                failure = state.error,
                error = error,
                uncertainMessage = state.uncertainMessage,
                busy = busy,
            ),
            wanted = runtime.wanted,
            paneBound = paneBound,
        )
    }

    init { runtime.bindWorkspace(workspace, connection::loadEndpoint) }

    fun attachActivity() = runtime.attachActivity()
    fun start() = runtime.start()
    fun stop() = runtime.stop()
    override fun onCleared() = runtime.close()
}
