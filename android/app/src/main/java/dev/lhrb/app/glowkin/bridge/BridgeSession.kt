package dev.lhrb.app.glowkin.bridge

import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort

/** Blocking ports belong on a worker. Invalidation never waits for an in-flight read. */
internal class BridgeSession(private val store: EndpointStorePort, private val transport: SnapshotTransportPort) : WorkspaceWriteGate {
    private val lock = Any()
    private val saveLock = Any()
    private var generation = 0L
    private var endpointGeneration = 0L
    private var changeInFlight = false
    @Volatile var state = WorkspaceState(endpoint = store.load())
        private set

    fun saveEndpoint(host: String, port: Int) {
        val endpoint = Endpoint.parse(host, port)
        synchronized(saveLock) {
            store.save(endpoint)
            synchronized(lock) {
                generation++
                endpointGeneration++
                changeInFlight = false
                state = WorkspaceState(endpoint = endpoint)
            }
        }
    }

    fun connect() = refresh(connecting = true)
    fun poll() = refresh(connecting = false)

    private fun refresh(connecting: Boolean) {
        val request = synchronized(lock) {
            val endpoint = state.endpoint ?: return
            val token = ++generation
            if (connecting) state = state.copy(status = ConnectionStatus.CONNECTING, error = null)
            endpoint to token
        }
        try {
            val snapshot = transport.fetch(request.first)
            synchronized(lock) {
                if (generation == request.second) state = state.copy(
                    status = ConnectionStatus.CONNECTED, snapshot = snapshot, stale = false,
                    error = null, needsReconciliation = false,
                )
            }
        } catch (failure: ConnectionFailure) {
            synchronized(lock) {
                if (generation == request.second) state = state.copy(
                    status = ConnectionStatus.DISCONNECTED, stale = state.snapshot != null, error = failure.error,
                )
            }
        }
    }

    fun disconnect() = synchronized(lock) {
        generation++
        state = state.copy(status = ConnectionStatus.DISCONNECTED, stale = state.snapshot != null, error = null)
    }

    /** Never retain the callback: only a fresh explicit edit may retry after reconciliation. */
    override fun admitWrite(
        onRefused: (WorkspaceState, ChangeOutcome) -> WorkspaceFeedback,
        onCompleted: (WorkspaceState, ChangeOutcome) -> WorkspaceFeedback,
        prepare: (WorkspaceState) -> (() -> ChangeOutcome)?,
    ): ChangeOutcome {
        fun refused(outcome: ChangeOutcome): ChangeOutcome {
            state = state.copy(feedback = onRefused(state, outcome))
            return outcome
        }
        val (token, send) = synchronized(lock) {
            if (state.needsReconciliation || changeInFlight) return refused(ChangeOutcome.RECONCILIATION_REQUIRED)
            if (state.status != ConnectionStatus.CONNECTED) return refused(ChangeOutcome.NOT_CONNECTED)
            val request = prepare(state) ?: return refused(ChangeOutcome.TARGET_UNAVAILABLE)
            changeInFlight = true
            endpointGeneration to request
        }
        var outcome = ChangeOutcome.UNCERTAIN
        try {
            outcome = try { send() } catch (_: ConnectionFailure) { ChangeOutcome.UNCERTAIN }
            return outcome
        } finally {
            synchronized(lock) {
                if (endpointGeneration == token) {
                    changeInFlight = false
                    val updated = state.copy(feedback = onCompleted(state, outcome))
                    state = if (outcome == ChangeOutcome.UNCERTAIN) {
                        // Reads begun before delivery completed cannot reconcile an uncertain change.
                        generation++
                        updated.copy(needsReconciliation = true, stale = updated.snapshot != null)
                    } else updated
                }
            }
        }
    }
}
