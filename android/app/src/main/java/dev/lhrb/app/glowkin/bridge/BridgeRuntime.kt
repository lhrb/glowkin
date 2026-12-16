package dev.lhrb.app.glowkin.bridge

import android.os.Handler
import android.os.Looper
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceBridge
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.BridgeConnectionPort
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject

internal enum class BridgeLifecycle(val clearsPane: Boolean) {
    BACKGROUND(false), RETRY(false), DISCONNECT(true), ENDPOINT_REPLACED(true),
}

/** Retained bridge I/O. Inventory and the following workspace reads share one network lease. */
internal class BridgeRuntime @Inject constructor(private val transport: SnapshotTransportPort) : BridgeConnectionPort {
    interface WorkspaceUpdates {
        fun beforeInvalidation()
        fun clearTransientReads()
        fun invalidatePane(reason: BridgeLifecycle)
        fun onInvalidated(state: WorkspaceState?)
        fun onInventory(state: WorkspaceState, error: String?)
        // Worker callback. Do not start a parallel poll or release the network lease here.
        fun readSelection(token: Long)
    }

    private lateinit var workspace: WorkspaceUpdates

    fun bindWorkspace(updates: WorkspaceUpdates, loadEndpoint: () -> Endpoint?) {
        check(!::workspace.isInitialized)
        workspace = updates
        worker.execute { session = BridgeSession(loadEndpoint(), transport) }
    }

    val worker = Executors.newSingleThreadScheduledExecutor()
    val main = Handler(Looper.getMainLooper())
    val feedWorker = Executors.newSingleThreadExecutor()
    val editWorker = Executors.newSingleThreadExecutor()
    val stopWorker = Executors.newSingleThreadExecutor()
    @Volatile private var session: BridgeSession? = null
    val workspaceBridge: WorkspaceBridge? get() = session
    @Volatile var epoch = 0L
        private set
    private var polling: ScheduledFuture<*>? = null
    var foreground = false
        private set
    var wanted = true
        private set
    var mutating = false
        private set
    fun beginMutation() { mutating = true }
    fun endMutation() { mutating = false }

    // A mutation reserves the idle HTTP worker before handing it any input. Reads try the same
    // reservation on the worker, so even already scheduled reads cannot jump ahead of it.
    private val network = Semaphore(1)
    fun reserveNetwork(): Boolean = network.tryAcquire()
    fun releaseNetwork() = network.release()

    fun attachActivity() {
        // A recreated Activity can restore the destination backed by this retained selection.
        wanted = true
    }

    fun start() {
        foreground = true
        schedule()
    }

    fun stop() {
        foreground = false
        invalidate(BridgeLifecycle.BACKGROUND)
    }

    fun close() {
        stop()
        feedWorker.shutdownNow()
        editWorker.shutdownNow()
        stopWorker.shutdown()
        worker.shutdownNow()
    }

    override fun disconnect() {
        wanted = false
        invalidate(BridgeLifecycle.DISCONNECT)
    }

    override fun retry() {
        wanted = true
        schedule()
    }

    override fun replaceEndpoint(persist: () -> Endpoint) {
        wanted = true
        invalidate(BridgeLifecycle.ENDPOINT_REPLACED)
        val token = epoch
        worker.execute {
            if (token != epoch) return@execute
            try {
                session!!.replaceEndpoint(persist())
                publish(token)
                main.post { if (token == epoch && foreground) schedule() }
            } catch (failure: IllegalStateException) {
                publish(token, failure.message)
            }
        }
    }

    private fun invalidate(reason: BridgeLifecycle) {
        workspace.beforeInvalidation()
        epoch++
        workspace.clearTransientReads()
        polling?.cancel(false)
        polling = null
        workspace.invalidatePane(reason)
        val connection = session
        connection?.disconnect() // No I/O; invalidates even a currently blocked HTTP response.
        workspace.onInvalidated(connection?.state)
    }

    private fun schedule() {
        invalidate(BridgeLifecycle.RETRY)
        if (!foreground) return
        val token = epoch
        polling = worker.scheduleWithFixedDelay({ refresh(token) }, 0, 2, TimeUnit.SECONDS)
    }

    inline fun readWhenIdle(read: () -> Unit) {
        if (!reserveNetwork()) return
        try { read() } finally { releaseNetwork() }
    }

    fun refresh(token: Long) = readWhenIdle {
        if (token != epoch) return
        val connection = session!!
        if (wanted && connection.state.endpoint != null) {
            if (connection.state.status != ConnectionStatus.CONNECTED) {
                publish(token, connecting = true)
                connection.connect()
            } else {
                connection.poll()
            }
        }
        // Stop may race the instant just before connect registers its read.
        // The worker is serial, so no newer request can be invalidated here.
        if (token != epoch) connection.disconnect()
        publish(token)
        workspace.readSelection(token)
    }

    private fun publish(token: Long, error: String? = null, connecting: Boolean = false) {
        val state = session!!.state.let {
            if (connecting) it.copy(status = ConnectionStatus.CONNECTING) else it
        }
        main.post {
            if (token == epoch && foreground) workspace.onInventory(state, error)
        }
    }

}
