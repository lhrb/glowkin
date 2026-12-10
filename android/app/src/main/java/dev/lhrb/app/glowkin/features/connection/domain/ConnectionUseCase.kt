package dev.lhrb.app.glowkin.features.connection.domain

import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort

data class Snapshot(
    val revision: String,
    val workspace: Workspace? = null,
    val startAgentEnabled: Boolean = false,
    val terminalInputEnabled: Boolean = false,
    val closeWindowEnabled: Boolean = false,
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
    val topic: String? = null,
)
enum class WindowMode { UNKNOWN, TERMINAL, PI }
enum class PaneActivity { BUSY, IDLE, DONE, NEEDS_INPUT, PERMISSION }
data class WorkspaceFolder(val key: String, val name: String)
data class PaneTarget(val session: SessionTarget, val windowId: String, val paneId: String)

internal data class CloseWindowTarget(
    val endpoint: Endpoint,
    val pane: PaneTarget,
    val bridgeRevision: String,
    val instanceId: String? = null,
)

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

    internal fun closeWindowTarget(window: WorkspaceWindow): CloseWindowTarget? =
        paneTarget(window)?.let { closeWindowTarget(it, instanceId = null) }

    internal fun closeWindowTarget(pane: PaneTarget, instanceId: String?): CloseWindowTarget? {
        val endpoint = endpoint ?: return null
        val snapshot = snapshot ?: return null
        if (!snapshot.closeWindowEnabled || needsReconciliation || status != ConnectionStatus.CONNECTED || stale) return null
        val workspace = snapshot.workspace as? Workspace.Ready ?: return null
        if (pane.session != workspace.target) return null
        val window = workspace.windows.singleOrNull { it.id == pane.windowId || it.paneId == pane.paneId } ?: return null
        if (window.id != pane.windowId || window.paneId != pane.paneId ||
            (instanceId == null && window.mode != WindowMode.PI)) return null
        return CloseWindowTarget(endpoint, pane, snapshot.revision, instanceId)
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
    private enum class Mutation { STANDARD, START_AGENT, CLOSE_WINDOW }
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
        return attemptChange(Mutation.START_AGENT) { current ->
            val workspace = current.snapshot?.workspace as? Workspace.Ready
            val window = workspace?.windows?.singleOrNull { it.id == anchor.id }
            if (current.endpoint == endpoint && current.snapshot?.revision == shown.snapshot?.revision &&
                window != null && window.folder == anchor.folder && current.startAgentTarget(window) == target) {
                { send(endpoint, target) }
            } else null
        }
    }

    internal fun closeWindow(
        target: CloseWindowTarget,
        chatIsCurrent: (ConnectionState) -> Boolean,
        send: (CloseWindowTarget) -> ChangeOutcome,
    ): ChangeOutcome = attemptChange(Mutation.CLOSE_WINDOW) { current ->
        if (current.closeWindowTarget(target.pane, target.instanceId) == target &&
            (target.instanceId == null || chatIsCurrent(current))) {
            { send(target) }
        } else null
    }

    /** Never retain the callback: only a fresh explicit edit may retry after reconciliation. */
    fun attemptChange(send: () -> ChangeOutcome): ChangeOutcome = attemptChange(Mutation.STANDARD) { send }

    private fun attemptChange(
        mutation: Mutation,
        prepare: (ConnectionState) -> (() -> ChangeOutcome)?,
    ): ChangeOutcome {
        val (token, send) = synchronized(lock) {
            if (state.needsReconciliation || changeInFlight) return ChangeOutcome.RECONCILIATION_REQUIRED
            if (state.status != ConnectionStatus.CONNECTED) return ChangeOutcome.NOT_CONNECTED
            val request = prepare(state) ?: run {
                if (mutation == Mutation.START_AGENT) state = state.copy(startAgentOutcome = ChangeOutcome.TARGET_UNAVAILABLE)
                return ChangeOutcome.TARGET_UNAVAILABLE
            }
            changeInFlight = true
            endpointGeneration to request
        }
        val outcome = try { send() } catch (_: ConnectionFailure) { ChangeOutcome.UNCERTAIN }
        synchronized(lock) {
            if (endpointGeneration == token) {
                changeInFlight = false
                val updated = if (mutation == Mutation.START_AGENT) state.copy(startAgentOutcome = outcome) else state
                val refreshRequired = outcome == ChangeOutcome.UNCERTAIN ||
                    (mutation == Mutation.CLOSE_WINDOW && outcome == ChangeOutcome.APPLIED)
                state = if (refreshRequired) {
                    // Reads begun before delivery completed cannot reconcile a close or an uncertain change.
                    generation++
                    updated.copy(needsReconciliation = true, stale = updated.snapshot != null,
                        changeOutcome = outcome.takeIf { mutation == Mutation.STANDARD })
                } else when (outcome) {
                    ChangeOutcome.APPLIED, ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED ->
                        updated.copy(changeOutcome = null)
                    else -> state
                }
            }
        }
        return outcome
    }
}
