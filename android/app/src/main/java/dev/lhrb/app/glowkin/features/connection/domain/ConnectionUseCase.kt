package dev.lhrb.app.glowkin.features.connection.domain

import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort

data class Snapshot(
    val revision: String,
    val workspace: Workspace? = null,
    val startAgentEnabled: Boolean = false,
    val terminalInputEnabled: Boolean = false,
)

sealed interface Workspace {
    data class Ready(val target: SessionTarget, val name: String, val windows: List<WorkspaceWindow>) : Workspace
    data object NoSession : Workspace
    data object MultipleSessions : Workspace
    data object Unavailable : Workspace
}

data class SessionTarget(val id: String, val generation: String)
data class WorkspaceWindow(
    val id: String,
    val name: String,
    val paneId: String? = null,
    val folder: WorkspaceFolder? = null,
    val activity: PaneActivity? = null,
    val unread: Boolean = false,
    val mode: WindowMode = WindowMode.UNKNOWN,
)
enum class WindowMode { UNKNOWN, TERMINAL, PI }
enum class PaneActivity { BUSY, IDLE, DONE, NEEDS_INPUT, PERMISSION }
data class WorkspaceFolder(val key: String, val name: String)
data class PaneTarget(val session: SessionTarget, val windowId: String, val paneId: String)

enum class ConnectionStatus { DISCONNECTED, CONNECTING, CONNECTED }
enum class ConnectionError { UNREACHABLE, PROTOCOL }
class ConnectionFailure(val error: ConnectionError) : Exception(error.name)
enum class ChangeOutcome { APPLIED, TARGET_UNAVAILABLE, REJECTED, UNCERTAIN, RECONCILIATION_REQUIRED, NOT_CONNECTED }

data class ConnectionState(
    val endpoint: Endpoint? = null,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val snapshot: Snapshot? = null,
    val stale: Boolean = false,
    val error: ConnectionError? = null,
    val needsReconciliation: Boolean = false,
    val changeOutcome: ChangeOutcome? = null,
    val startAgentOutcome: ChangeOutcome? = null,
) {
    fun paneTarget(window: WorkspaceWindow): PaneTarget? {
        val workspace = snapshot?.workspace as? Workspace.Ready ?: return null
        val pane = window.paneId ?: return null
        if (status != ConnectionStatus.CONNECTED || stale || window !in workspace.windows) return null
        return PaneTarget(workspace.target, window.id, pane)
    }

    fun chatTarget(window: WorkspaceWindow): PaneTarget? =
        if (window.mode == WindowMode.TERMINAL) null else paneTarget(window)

    fun startAgentTarget(window: WorkspaceWindow): PaneTarget? {
        if (endpoint == null || snapshot?.startAgentEnabled != true || needsReconciliation || window.folder == null) return null
        return paneTarget(window)
    }

    fun canRead(target: PaneTarget): Boolean {
        val workspace = snapshot?.workspace as? Workspace.Ready ?: return false
        return status == ConnectionStatus.CONNECTED && !stale && workspace.target == target.session &&
            workspace.windows.any { it.id == target.windowId && it.paneId == target.paneId }
    }
}

/** Blocking ports belong on a worker. Invalidation never waits for an in-flight read. */
class ConnectionUseCase(private val store: EndpointStorePort, private val transport: SnapshotTransportPort) {
    private val lock = Any()
    private val saveLock = Any()
    private var generation = 0L
    private var endpointGeneration = 0L
    private var changeInFlight = false
    @Volatile var state = ConnectionState(endpoint = store.load())
        private set

    fun saveEndpoint(host: String, port: Int) {
        val endpoint = Endpoint.parse(host, port)
        synchronized(saveLock) {
            store.save(endpoint)
            synchronized(lock) {
                generation++
                endpointGeneration++
                changeInFlight = false
                state = ConnectionState(endpoint = endpoint)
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

    fun startAgent(shown: ConnectionState, anchor: WorkspaceWindow, send: (Endpoint, PaneTarget) -> ChangeOutcome): ChangeOutcome {
        val endpoint = shown.endpoint ?: return ChangeOutcome.NOT_CONNECTED
        val target = shown.startAgentTarget(anchor) ?: return ChangeOutcome.TARGET_UNAVAILABLE
        return attemptChange(startingAgent = true) { current ->
            val workspace = current.snapshot?.workspace as? Workspace.Ready
            val window = workspace?.windows?.singleOrNull { it.id == anchor.id }
            if (current.endpoint == endpoint && current.snapshot?.revision == shown.snapshot?.revision &&
                window != null && window.folder == anchor.folder && current.startAgentTarget(window) == target) {
                { send(endpoint, target) }
            } else null
        }
    }

    /** Never retain the callback: only a fresh explicit edit may retry after reconciliation. */
    fun attemptChange(send: () -> ChangeOutcome): ChangeOutcome = attemptChange(startingAgent = false) { send }

    private fun attemptChange(
        startingAgent: Boolean,
        prepare: (ConnectionState) -> (() -> ChangeOutcome)?,
    ): ChangeOutcome {
        val (token, send) = synchronized(lock) {
            if (state.needsReconciliation || changeInFlight) return ChangeOutcome.RECONCILIATION_REQUIRED
            if (state.status != ConnectionStatus.CONNECTED) return ChangeOutcome.NOT_CONNECTED
            val request = prepare(state) ?: run {
                if (startingAgent) state = state.copy(startAgentOutcome = ChangeOutcome.TARGET_UNAVAILABLE)
                return ChangeOutcome.TARGET_UNAVAILABLE
            }
            changeInFlight = true
            endpointGeneration to request
        }
        val outcome = try { send() } catch (_: ConnectionFailure) { ChangeOutcome.UNCERTAIN }
        synchronized(lock) {
            if (endpointGeneration == token) {
                changeInFlight = false
                val updated = if (startingAgent) state.copy(startAgentOutcome = outcome) else state
                state = when (outcome) {
                    ChangeOutcome.UNCERTAIN -> {
                        // Reads begun before delivery became uncertain cannot reconcile it.
                        generation++
                        updated.copy(needsReconciliation = true, stale = updated.snapshot != null,
                            changeOutcome = if (startingAgent) null else outcome)
                    }
                    ChangeOutcome.APPLIED, ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED ->
                        updated.copy(changeOutcome = null)
                    ChangeOutcome.RECONCILIATION_REQUIRED, ChangeOutcome.NOT_CONNECTED -> state
                }
            }
        }
        return outcome
    }
}
