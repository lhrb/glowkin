package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import org.junit.Assert.*
import org.junit.Test

class ConnectionControllerTest {
    @Test fun `loads one saved endpoint and replaces it on the bridge worker turn`() {
        val original = Endpoint.parse("pc.home", 8787)
        val replacement = Endpoint.parse("100.101.102.103", 9000)
        val store = MemoryStore(original)
        val worker = QueuedBridge()
        val connection = ConnectionController(store, worker)

        assertEquals(original, connection.loadEndpoint())
        assertNull(worker.pending)
        connection.replace(replacement)
        assertEquals(original, connection.loadEndpoint())
        assertEquals(replacement, worker.pending!!.invoke())
        assertEquals(replacement, ConnectionController(store, QueuedBridge()).loadEndpoint())
    }

    private class MemoryStore(var endpoint: Endpoint) : EndpointStorePort {
        override fun load() = endpoint
        override fun save(endpoint: Endpoint) { this.endpoint = endpoint }
    }

    private class QueuedBridge : BridgeConnectionPort {
        var pending: (() -> Endpoint)? = null
        override fun replaceEndpoint(persist: () -> Endpoint) { pending = persist }
        override fun retry() = error("Unexpected retry")
        override fun disconnect() = error("Unexpected disconnect")
    }
}
