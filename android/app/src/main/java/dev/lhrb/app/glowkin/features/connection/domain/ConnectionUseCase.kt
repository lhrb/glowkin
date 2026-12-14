package dev.lhrb.app.glowkin.features.connection.domain

import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort

data class Snapshot(
    val revision: String,
    val workspace: Workspace? = null,
    val startAgentEnabled: Boolean = false,
    val terminalInputEnabled: Boolean = false,
    val openProjectEnabled: Boolean = false,
)

sealed interface Workspace {
    data class Ready(val target: SessionTarget, val name: String, val panes: List<WorkspacePane>) : Workspace {
        fun findPane(target: PaneTarget): WorkspacePane? = if (this.target == target.session) {
            panes.singleOrNull { it.windowId == target.windowId && it.paneId == target.paneId }
        } else null
    }
    data object NoSession : Workspace
    data object MultipleSessions : Workspace
    data object Unavailable : Workspace
}

data class SessionTarget(val id: String, val generation: String)
internal data class ProjectTarget(val endpoint: Endpoint, val session: SessionTarget, val revision: String) {
    fun isAvailable(state: ConnectionState): Boolean =
        state.status == ConnectionStatus.CONNECTED && !state.stale && !state.needsReconciliation &&
            state.snapshot?.openProjectEnabled == true && from(state) == this

    companion object {
        fun from(state: ConnectionState): ProjectTarget? {
            val endpoint = state.endpoint ?: return null
            val snapshot = state.snapshot ?: return null
            val workspace = snapshot.workspace as? Workspace.Ready ?: return null
            return ProjectTarget(endpoint, workspace.target, snapshot.revision)
        }
    }
}

data class WorkspacePane(
    val windowId: String,
    val name: String?,
    val paneId: String,
    val folder: WorkspaceFolder? = null,
    val activity: PaneActivity? = null,
    val unread: Boolean = false,
    val mode: PaneMode = PaneMode.UNKNOWN,
    val topic: String? = null,
    val eligible: Boolean = true,
    val workingDirectory: String? = null,
)
enum class PaneMode { UNKNOWN, TERMINAL, PI }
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
    fun paneTarget(pane: WorkspacePane): PaneTarget? {
        val workspace = snapshot?.workspace as? Workspace.Ready ?: return null
        val target = PaneTarget(workspace.target, pane.windowId, pane.paneId)
        return target.takeIf { readablePane(it) == pane }
    }

    fun chatTarget(pane: WorkspacePane): PaneTarget? =
        if (pane.mode == PaneMode.TERMINAL) null else paneTarget(pane)

    fun startAgentTarget(pane: WorkspacePane): PaneTarget? {
        if (endpoint == null || snapshot?.startAgentEnabled != true || needsReconciliation || pane.folder == null) return null
        return paneTarget(pane)
    }

    fun readablePane(target: PaneTarget): WorkspacePane? {
        if (status != ConnectionStatus.CONNECTED || stale) return null
        return (snapshot?.workspace as? Workspace.Ready)?.findPane(target)?.takeIf { it.eligible }
    }

    fun canRead(target: PaneTarget): Boolean = readablePane(target) != null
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

    fun startAgent(shown: ConnectionState, anchor: WorkspacePane, send: (Endpoint, PaneTarget) -> ChangeOutcome): ChangeOutcome {
        val endpoint = shown.endpoint ?: return ChangeOutcome.NOT_CONNECTED
        val target = shown.startAgentTarget(anchor) ?: return ChangeOutcome.TARGET_UNAVAILABLE
        return attemptChange(startAgent = true) { current ->
            val workspace = current.snapshot?.workspace as? Workspace.Ready
            val pane = workspace?.findPane(target)
            if (current.endpoint == endpoint && current.snapshot?.revision == shown.snapshot?.revision &&
                pane != null && pane.folder == anchor.folder && current.startAgentTarget(pane) == target) {
                { send(endpoint, target) }
            } else null
        }
    }

    internal fun openProject(target: ProjectTarget, send: () -> ChangeOutcome): ChangeOutcome =
        attemptChange(startAgent = true) { current -> send.takeIf { target.isAvailable(current) } }

    /** Never retain the callback: only a fresh explicit edit may retry after reconciliation. */
    fun attemptChange(send: () -> ChangeOutcome): ChangeOutcome = attemptChange(startAgent = false) { send }

    private fun attemptChange(
        startAgent: Boolean,
        prepare: (ConnectionState) -> (() -> ChangeOutcome)?,
    ): ChangeOutcome {
        val (token, send) = synchronized(lock) {
            if (state.needsReconciliation || changeInFlight) return ChangeOutcome.RECONCILIATION_REQUIRED
            if (state.status != ConnectionStatus.CONNECTED) return ChangeOutcome.NOT_CONNECTED
            val request = prepare(state) ?: run {
                if (startAgent) state = state.copy(startAgentOutcome = ChangeOutcome.TARGET_UNAVAILABLE)
                return ChangeOutcome.TARGET_UNAVAILABLE
            }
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
                    val updated = if (startAgent) state.copy(startAgentOutcome = outcome) else state
                    state = if (outcome == ChangeOutcome.UNCERTAIN) {
                        // Reads begun before delivery completed cannot reconcile an uncertain change.
                        generation++
                        updated.copy(needsReconciliation = true, stale = updated.snapshot != null,
                            changeOutcome = outcome.takeIf { !startAgent })
                    } else when (outcome) {
                        ChangeOutcome.APPLIED, ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED ->
                            updated.copy(changeOutcome = null)
                        else -> state
                    }
                }
            }
        }
    }
}
