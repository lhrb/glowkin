package dev.lhrb.app.glowkin.features.connection.domain

import dev.lhrb.app.glowkin.bridge.BridgeSession
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class BridgeSessionTest {
    @Test fun `accepts DNS WLAN Tailscale IPv4 and IPv6 with boundary ports`() {
        for (host in listOf("pc", "pc.home", "pc.tail123.ts.net", "192.168.1.10", "100.101.102.103", "::1", "fd7a:115c:a1e0::1234", "[::1]")) {
            for (port in listOf(1, 65535)) {
                val endpoint = Endpoint.parse(host, port)
                assertEquals("host=$host", host.removePrefix("[").removeSuffix("]"), endpoint.host)
                assertEquals(port, endpoint.port)
            }
        }
    }

    @Test fun `rejects URLs malformed addresses and invalid ports without replacing saved endpoint`() {
        val saved = Endpoint.parse("pc.home", 8787)
        val store = MemoryStore(saved)
        val transport = FakeTransport()
        val connection = BridgeSession(store, transport)
        for (host in listOf("", " ", "http://pc", "pc/path", "pc?x=1", "user@pc", "pc:8787", "999.1.1.1", "192.168.1", "bad host", "-pc.home", "pc..home", "[::1", "::gg", "[pc]")) {
            assertInvalid { connection.saveEndpoint(host, 8787) }
            assertEquals("rejected host=$host", saved, store.endpoint)
        }
        for (port in listOf(-1, 0, 65536)) {
            assertInvalid { connection.saveEndpoint("pc", port) }
            assertEquals(saved, store.endpoint)
        }
        assertTrue(transport.requested.isEmpty())
    }

    @Test fun `saves replaces and reloads exactly one endpoint without connecting on recreation`() {
        val store = MemoryStore()
        val transport = FakeTransport()
        val first = BridgeSession(store, transport)
        first.saveEndpoint("pc.home", 8787)
        first.connect()
        first.saveEndpoint("100.101.102.103", 9000)
        val replacement = Endpoint.parse("100.101.102.103", 9000)
        assertEquals(replacement, store.endpoint)
        assertEquals(replacement, first.state.endpoint)
        assertEquals(ConnectionStatus.DISCONNECTED, first.state.status)
        assertNull("old server data must not appear under the replacement", first.state.snapshot)
        val recreated = BridgeSession(store, transport)
        assertEquals(replacement, recreated.state.endpoint)
        assertEquals(ConnectionStatus.DISCONNECTED, recreated.state.status)
        assertEquals(1, transport.requested.size)
    }

    @Test fun `connect exposes connecting until authoritative snapshot arrives and disconnect retains stale data`() {
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        transport.fetch = {
            assertEquals(ConnectionStatus.CONNECTING, connection.state.status)
            Snapshot("before-restart")
        }
        connection.connect()
        assertEquals(ConnectionStatus.CONNECTED, connection.state.status)
        assertEquals(Snapshot("before-restart"), connection.state.snapshot)
        assertFalse(connection.state.stale)
        connection.disconnect()
        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        assertEquals(Snapshot("before-restart"), connection.state.snapshot)
        assertTrue(connection.state.stale)
        assertEquals("disconnect performs no remote action", 1, transport.requested.size)
    }

    @Test fun `failed polling preserves endpoint and stale snapshot then reconnect replaces rather than merges`() {
        val endpoint = Endpoint.parse("pc", 8787)
        val store = MemoryStore(endpoint)
        val transport = FakeTransport()
        val connection = BridgeSession(store, transport)
        connection.connect()
        transport.fetch = { throw ConnectionFailure(ConnectionError.UNREACHABLE) }
        connection.poll()
        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        assertEquals(ConnectionError.UNREACHABLE, connection.state.error)
        assertEquals(endpoint, connection.state.endpoint)
        assertEquals(endpoint, store.endpoint)
        assertEquals(Snapshot("initial"), connection.state.snapshot)
        assertTrue(connection.state.stale)
        transport.fetch = { Snapshot("new-server-revision") }
        connection.connect()
        assertEquals(ConnectionStatus.CONNECTED, connection.state.status)
        assertEquals(Snapshot("new-server-revision"), connection.state.snapshot)
        assertFalse(connection.state.stale)
        assertNull(connection.state.error)
        transport.fetch = { Snapshot("next-poll") }
        connection.poll()
        assertEquals(Snapshot("next-poll"), connection.state.snapshot)
    }

    @Test fun `split siblings open separately and moving one invalidates only its original target`() {
        val session = SessionTarget("$0", "generation")
        val first = WorkspacePane("@1", "agent", "%1")
        val sibling = first.copy(paneId = "%2")
        fun snapshot(vararg panes: WorkspacePane) = Snapshot("revision", Workspace.Ready(session, "work", panes.toList()))
        val transport = FakeTransport().apply { fetch = { snapshot(first, sibling) } }
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        val firstTarget = PaneTarget(session, "@1", "%1")
        val siblingTarget = PaneTarget(session, "@1", "%2")
        assertEquals(firstTarget, connection.state.chatTarget(first))
        assertEquals(siblingTarget, connection.state.chatTarget(sibling))

        val moved = sibling.copy(windowId = "@2")
        transport.fetch = { snapshot(first, moved) }
        connection.poll()
        assertTrue(connection.state.canRead(firstTarget))
        assertFalse(connection.state.canRead(siblingTarget))
        assertEquals(PaneTarget(session, "@2", "%2"), connection.state.chatTarget(moved))
    }

    @Test fun `project launch rechecks capability and exact binding but not changing panes`() {
        val session = Workspace.Ready(SessionTarget("$0", "gen"), "work", emptyList())
        val snapshot = Snapshot("revision", session, openProjectEnabled = true)
        val transport = FakeTransport().apply { fetch = { snapshot } }
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        val target = checkNotNull(ProjectTarget.from(connection.state))
        assertTrue(target.isAvailable(connection.state)) // An empty tmux session still has a launch target.
        for (replacement in listOf(
            snapshot.copy(openProjectEnabled = false),
            snapshot.copy(workspace = Workspace.MultipleSessions),
            snapshot.copy(workspace = session.copy(target = session.target.copy(generation = "new"))),
            snapshot.copy(revision = "restarted bridge"),
        )) {
            transport.fetch = { replacement }
            connection.poll()
            assertFalse(target.isAvailable(connection.state))
            assertEquals(ChangeOutcome.TARGET_UNAVAILABLE, connection.openProject(target) { error("Not eligible") })
        }
        transport.fetch = { snapshot.copy(workspace = session.copy(panes = listOf(WorkspacePane("@1", "agent", "%1")))) }
        connection.poll()
        assertEquals(ChangeOutcome.APPLIED, connection.openProject(target) { ChangeOutcome.APPLIED })
        connection.disconnect()
        assertFalse(target.isAvailable(connection.state))
        assertEquals(ChangeOutcome.NOT_CONNECTED, connection.openProject(target) { error("Disconnected") })
        connection.saveEndpoint("pc", 8788)
        connection.connect()
        assertEquals(ChangeOutcome.TARGET_UNAVAILABLE, connection.openProject(target) { error("Different port") })
    }

    @Test fun `unexpected project delivery failure requires reconciliation and keeps a launch notice`() {
        val session = Workspace.Ready(SessionTarget("$0", "gen"), "work", emptyList())
        val transport = FakeTransport().apply { fetch = { Snapshot("revision", session, openProjectEnabled = true) } }
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        val target = checkNotNull(ProjectTarget.from(connection.state))
        val failure = IllegalStateException("unexpected delivery failure")
        try {
            connection.openProject(target) { throw failure }
            fail("Expected the delivery failure to propagate")
        } catch (caught: IllegalStateException) {
            assertSame(failure, caught)
        }
        assertEquals(ChangeOutcome.UNCERTAIN, connection.state.feedback.startAgentOutcome)
        assertNull(connection.state.feedback.changeOutcome)
        assertTrue(connection.state.needsReconciliation)
        assertFalse(target.isAvailable(connection.state))
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.openProject(target) { error("Not reconciled") })
        connection.poll()
        assertEquals(ChangeOutcome.UNCERTAIN, connection.state.feedback.startAgentOutcome)
        assertEquals(ChangeOutcome.APPLIED, connection.openProject(target) { ChangeOutcome.APPLIED })
    }

    @Test fun `initial unreachable or incompatible bridge never becomes connected`() {
        for (error in listOf(ConnectionError.UNREACHABLE, ConnectionError.PROTOCOL)) {
            val endpoint = Endpoint.parse("pc", 8787)
            val transport = FakeTransport().apply { fetch = { throw ConnectionFailure(error) } }
            val connection = BridgeSession(MemoryStore(endpoint), transport)
            connection.connect()
            assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
            assertEquals(error, connection.state.error)
            assertEquals(endpoint, connection.state.endpoint)
            assertNull(connection.state.snapshot)
        }
    }

    @Test fun `uncertain change is reported never replayed and blocks another attempt until reconciliation`() {
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        var sends = 0
        val send = { sends++; ChangeOutcome.UNCERTAIN }
        assertEquals(ChangeOutcome.NOT_CONNECTED, connection.attemptChange(send))
        assertEquals(0, sends)
        connection.connect()
        assertEquals(ChangeOutcome.UNCERTAIN, connection.attemptChange(send))
        assertTrue(connection.state.needsReconciliation)
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.attemptChange(send))
        transport.fetch = { throw ConnectionFailure(ConnectionError.UNREACHABLE) }
        connection.poll()
        connection.connect()
        assertTrue(connection.state.needsReconciliation)
        assertEquals(1, sends)
        transport.fetch = { Snapshot("authoritative-after-delivery") }
        connection.connect()
        connection.poll()
        assertFalse(connection.state.needsReconciliation)
        assertEquals("polling and reconnect must never invoke the previous change", 1, sends)
        assertEquals(ChangeOutcome.APPLIED, connection.attemptChange { sends++; ChangeOutcome.APPLIED })
        assertEquals(2, sends)
    }

    @Test fun `start agent validates the displayed project and requires fresh inventory after uncertainty`() {
        val endpoint = Endpoint.parse("pc", 8787)
        val session = SessionTarget("\$0", "generation")
        val anchor = WorkspacePane("@1", "agent", "%1", WorkspaceFolder("folder", "project"))
        val sibling = anchor.copy(paneId = "%2")
        val workspace = Workspace.Ready(session, "work", listOf(sibling, anchor))
        var snapshot = Snapshot("bridge", workspace, startAgentEnabled = true)
        val transport = FakeTransport().apply { fetch = { snapshot } }
        val connection = BridgeSession(MemoryStore(endpoint), transport)
        connection.connect()
        val shown = connection.state
        assertNull(shown.startAgentTarget(anchor.copy(folder = null)))
        assertNull(shown.startAgentTarget(anchor.copy(paneId = "%3")))
        val rejectSend: (Endpoint, PaneTarget) -> ChangeOutcome = { _, _ -> error("must not launch") }
        val original = snapshot
        for (changed in listOf(
            original.copy(startAgentEnabled = false),
            original.copy(revision = "new-bridge"),
            original.copy(workspace = workspace.copy(panes = listOf(sibling))),
            original.copy(workspace = workspace.copy(panes = listOf(sibling, anchor.copy(windowId = "@2")))),
            original.copy(workspace = workspace.copy(panes = listOf(sibling, anchor.copy(eligible = false)))),
            original.copy(workspace = workspace.copy(panes = listOf(sibling, anchor.copy(folder = WorkspaceFolder("other", "other"))))),
        )) {
            snapshot = changed
            connection.poll()
            assertEquals(ChangeOutcome.TARGET_UNAVAILABLE, connection.startAgent(shown, anchor, rejectSend))
        }
        snapshot = original
        connection.poll()
        var sends = 0
        val result = connection.startAgent(shown, anchor) { address, target ->
            assertEquals(endpoint, address)
            assertEquals(PaneTarget(session, anchor.windowId, anchor.paneId), target)
            sends++
            assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.startAgent(shown, anchor, rejectSend))
            ChangeOutcome.UNCERTAIN
        }
        assertEquals(ChangeOutcome.UNCERTAIN, result)
        assertNull(connection.state.startAgentTarget(anchor))
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.startAgent(shown, anchor, rejectSend))
        connection.poll()
        assertEquals(1, sends)
        assertEquals(ChangeOutcome.UNCERTAIN, connection.state.feedback.startAgentOutcome)
        assertNotNull(connection.state.startAgentTarget(anchor))
    }

    @Test fun `transport failure after change invocation is uncertain and never replayed`() {
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        var sends = 0
        assertEquals(ChangeOutcome.UNCERTAIN, connection.attemptChange {
            sends++
            throw ConnectionFailure(ConnectionError.UNREACHABLE)
        })
        assertTrue(connection.state.needsReconciliation)
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.attemptChange {
            sends++
            ChangeOutcome.APPLIED
        })
        connection.disconnect()
        assertTrue(connection.state.stale)
        connection.connect()
        connection.poll()
        assertFalse(connection.state.needsReconciliation)
        assertEquals("reconciliation must not replay a possibly delivered change", 1, sends)
    }

    @Test fun `in-flight snapshot cannot reconnect after local disconnect`() {
        val endpoint = Endpoint.parse("pc", 8787)
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(endpoint), transport)
        connection.connect()
        transport.fetch = {
            connection.disconnect()
            Snapshot("arrived-after-disconnect")
        }

        connection.poll()

        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        assertEquals(endpoint, connection.state.endpoint)
        assertEquals(Snapshot("initial"), connection.state.snapshot)
        assertTrue("retained data must stay stale after disconnect", connection.state.stale)
    }

    @Test fun `in-flight old-server snapshot cannot populate or reconnect a replacement endpoint`() {
        val store = MemoryStore(Endpoint.parse("old-pc", 8787))
        val transport = FakeTransport()
        val connection = BridgeSession(store, transport)
        val replacement = Endpoint.parse("new-pc", 9000)
        transport.fetch = {
            connection.saveEndpoint(replacement.host, replacement.port)
            Snapshot("old-server-response")
        }

        connection.connect()

        assertEquals(replacement, store.endpoint)
        assertEquals(replacement, connection.state.endpoint)
        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        assertNull("old-server data must not appear under the replacement", connection.state.snapshot)
    }

    @Test fun `disconnect during change delivery cannot discard subsequent uncertainty`() {
        val endpoint = Endpoint.parse("pc", 8787)
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(endpoint), transport)
        connection.connect()
        var sends = 0

        assertEquals(ChangeOutcome.UNCERTAIN, connection.attemptChange {
            sends++
            connection.disconnect()
            ChangeOutcome.UNCERTAIN
        })

        assertEquals(endpoint, connection.state.endpoint)
        assertEquals(ConnectionStatus.DISCONNECTED, connection.state.status)
        assertTrue("disconnect must not discard uncertain delivery for the same endpoint", connection.state.needsReconciliation)
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.attemptChange {
            sends++
            ChangeOutcome.APPLIED
        })
        assertEquals(1, sends)
        connection.connect()
        assertFalse(connection.state.needsReconciliation)
        assertEquals("reconnect must not replay the uncertain change", 1, sends)
    }

    @Test fun `snapshot received during delivery cannot reconcile a subsequently uncertain outcome`() {
        val endpoint = Endpoint.parse("pc", 8787)
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(endpoint), transport)
        connection.connect()
        transport.fetch = { Snapshot("before-uncertain-outcome") }
        var sends = 0

        assertEquals(ChangeOutcome.UNCERTAIN, connection.attemptChange {
            sends++
            connection.poll()
            ChangeOutcome.UNCERTAIN
        })

        assertEquals(endpoint, connection.state.endpoint)
        assertEquals(Snapshot("before-uncertain-outcome"), connection.state.snapshot)
        assertTrue("a preceding snapshot cannot reconcile a later uncertain outcome", connection.state.needsReconciliation)
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.attemptChange {
            sends++
            ChangeOutcome.APPLIED
        })
        assertEquals(1, sends)
        transport.fetch = { Snapshot("after-uncertain-outcome") }
        connection.poll()
        assertFalse(connection.state.needsReconciliation)
        assertEquals("reconciliation must not replay the uncertain change", 1, sends)
    }

    @Test fun `held older read and failed newer read cannot reconcile uncertain delivery`() {
        val transport = FakeTransport()
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        transport.fetch = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            Snapshot("started-before-uncertainty")
        }
        val oldRead = thread { connection.poll() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(ChangeOutcome.UNCERTAIN, connection.attemptChange { ChangeOutcome.UNCERTAIN })
        } finally {
            release.countDown()
            oldRead.join(5000)
        }
        assertFalse(oldRead.isAlive)
        assertEquals(Snapshot("initial"), connection.state.snapshot)
        assertTrue(connection.state.needsReconciliation)
        transport.fetch = { throw ConnectionFailure(ConnectionError.UNREACHABLE) }
        connection.poll()
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.attemptChange { error("must not send") })
        transport.fetch = { Snapshot("started-after-uncertainty") }
        connection.poll()
        assertFalse(connection.state.needsReconciliation)
        assertEquals(Snapshot("started-after-uncertainty"), connection.state.snapshot)
    }

    @Test fun `close eligibility uses the full inventory and requires verified unambiguous rows`() {
        val pi = WorkspacePane("@1", "Moss", "%1", mode = PaneMode.PI, piInstanceId = "a".repeat(32))
        val split = WorkspacePane("@1", null, "%2", mode = PaneMode.TERMINAL, eligible = false)
        val other = WorkspacePane("@2", null, "%3", mode = PaneMode.TERMINAL)
        fun state(vararg panes: WorkspacePane) = WorkspaceState(
            endpoint = Endpoint.parse("pc", 8787), status = ConnectionStatus.CONNECTED,
            snapshot = Snapshot("revision", Workspace.Ready(SessionTarget("$0", "gen"), "work", panes.toList()),
                closePaneEnabled = true),
        )
        val mixed = state(pi, split, other)
        val target = mixed.closePaneTarget(pi)!!
        assertEquals(pi.piInstanceId, target.instanceId)
        assertEquals(ClosePaneImpact.PANE, target.impact) // Includes an ineligible sibling on another tab.
        assertEquals(ClosePaneImpact.WINDOW, mixed.closePaneTarget(other)?.impact)
        assertEquals(ClosePaneImpact.FINAL_PANE, state(pi).closePaneTarget(pi)?.impact)
        assertNull(mixed.closePaneTarget(split))
        assertNull(mixed.copy(snapshot = mixed.snapshot?.copy(closePaneEnabled = false)).closePaneTarget(pi))
        assertNull(mixed.copy(stale = true).closePaneTarget(pi))
        assertNull(mixed.copy(needsReconciliation = true).closePaneTarget(pi))
        assertNull(state(pi, pi).closePaneTarget(pi))
        val unverified = pi.copy(piInstanceId = null)
        assertNull(state(unverified).closePaneTarget(unverified))
        val unknown = pi.copy(mode = PaneMode.UNKNOWN)
        assertNull(state(unknown).closePaneTarget(unknown))
    }

    @Test fun `close revalidates the confirmed instance and layout and reconciles without resending`() {
        val session = SessionTarget("$0", "gen")
        val pi = WorkspacePane("@1", "Moss", "%1", mode = PaneMode.PI, piInstanceId = "a".repeat(32))
        val terminal = WorkspacePane("@2", null, "%2", mode = PaneMode.TERMINAL)
        fun snapshot(vararg panes: WorkspacePane) = Snapshot("revision", Workspace.Ready(session, "work", panes.toList()),
            closePaneEnabled = true)
        val transport = FakeTransport().apply { fetch = { snapshot(pi, terminal) } }
        val connection = BridgeSession(MemoryStore(Endpoint.parse("pc", 8787)), transport)
        connection.connect()
        val confirmed = connection.state.closePaneTarget(pi)!!
        for (next in listOf(snapshot(pi.copy(piInstanceId = "b".repeat(32)), terminal),
            snapshot(pi, terminal.copy(windowId = pi.windowId)), snapshot(pi))) {
            transport.fetch = { next }
            connection.poll()
            assertEquals(ChangeOutcome.TARGET_UNAVAILABLE, connection.closePane(confirmed) { error("must not send") })
        }
        val finalPane = connection.state.closePaneTarget(pi)!!
        assertEquals(ChangeOutcome.LAST_PANE, connection.closePane(finalPane) { error("must not send") })

        transport.fetch = { snapshot(pi, terminal) }
        connection.poll()
        var sends = 0
        assertEquals(ChangeOutcome.UNCERTAIN, connection.closePane(confirmed) {
            assertEquals(confirmed, it)
            sends++
            ChangeOutcome.UNCERTAIN
        })
        assertEquals(ClosePaneResult(confirmed, ChangeOutcome.UNCERTAIN), connection.state.feedback.closePaneResult)
        assertTrue(connection.state.needsReconciliation)
        assertEquals(ChangeOutcome.RECONCILIATION_REQUIRED, connection.closePane(confirmed) { error("must not send") })
        assertEquals(ChangeOutcome.UNCERTAIN, connection.state.feedback.closePaneResult?.outcome)
        assertNull(connection.state.feedback.changeOutcome) // Not draft uncertainty.
        transport.fetch = { snapshot(terminal) }
        connection.poll()
        assertFalse(connection.state.needsReconciliation)
        assertEquals(1, sends)
    }

    private fun assertInvalid(block: () -> Unit) {
        try {
            block()
            fail("Expected InvalidEndpoint")
        } catch (_: InvalidEndpoint) { }
    }

    private class MemoryStore(var endpoint: Endpoint? = null) : EndpointStorePort {
        override fun load(): Endpoint? = endpoint
        override fun save(endpoint: Endpoint) { this.endpoint = endpoint }
    }

    private class FakeTransport : SnapshotTransportPort {
        val requested = mutableListOf<Endpoint>()
        var fetch: () -> Snapshot = { Snapshot("initial") }
        override fun fetch(endpoint: Endpoint): Snapshot {
            requested += endpoint
            return fetch()
        }
    }
}
