package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.workspace.domain.*
import org.junit.Assert.*
import org.junit.Test

class PiStopRequestsTest {
    private val endpoint = Endpoint.parse("bridge.test", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val workspace = Workspace.Ready(session, "work", listOf(WorkspacePane("window", "Pi", "pane")))
    private val state = WorkspaceState(endpoint, ConnectionStatus.CONNECTED, Snapshot("bridge", workspace))
    private val run = PiStopRun("pi", "a".repeat(32))
    private val working = PiChatSnapshot(run.instanceId, "draft", "PC text", emptyList(), null,
        PiActivity.WORKING, queued = true, inputEnabled = true, stopRevision = run.revision)

    @Test fun onlyTheShownLiveRunCanBeDispatchedToTheStillSelectedFreshTarget() {
        val requests = PiStopRequests()
        val chosen = selection()
        val shown = chosen.route as PiPaneRoute.Chat
        assertTrue(requests.view(chosen, state, shown, locked = false).enabled)
        assertNull(requests.view(chosen, state, shown, locked = true).run)
        for (notLive in listOf(
            shown to state.copy(stale = true),
            shown to state.copy(needsReconciliation = true),
            shown to state.copy(endpoint = Endpoint.parse("other.test", 8080)),
            shown to state.copy(snapshot = Snapshot("restarted", workspace)),
            shown to state.copy(snapshot = Snapshot("bridge", workspace.copy(panes = emptyList()))),
            shown.copy(pause = PiChatPause.UNAVAILABLE) to state,
            shown.copy(instanceId = "other-instance") to state,
            shown.copy(snapshot = working.copy(stopRevision = null)) to state,
            shown.copy(snapshot = working.copy(inputEnabled = false)) to state,
            shown.copy(snapshot = working.copy(activity = PiActivity.IDLE)) to state,
            shown.copy(snapshot = working.copy(stopRevision = "b".repeat(32))) to state,
        )) {
            chosen.route = notLive.first
            assertNull(requests.view(chosen, notLive.second, shown, locked = false).run)
            assertNull(requests.begin(chosen, notLive.second, run))
        }
        chosen.route = shown
        val request = checkNotNull(requests.begin(chosen, state, run))
        assertTrue(request.canDispatch(chosen, state))
        assertFalse(request.canDispatch(selection(), state)) // A → B → A is a new selection.
        assertFalse(request.canDispatch(chosen, state.copy(stale = true)))
        chosen.route = shown.copy(snapshot = working.copy(stopRevision = "b".repeat(32)))
        assertFalse(request.canDispatch(chosen, state))
    }

    @Test fun pendingAndAcceptedRequestsDoNotRepeatOrChangePiState() {
        val requests = PiStopRequests()
        val chosen = selection()
        val shown = chosen.route as PiPaneRoute.Chat
        val request = checkNotNull(requests.begin(chosen, state, run))
        assertEquals(PiStopView(run, pending = true), requests.view(chosen, state, shown, locked = false))
        assertNull(requests.begin(chosen, state, run))
        requests.finish(request, PiStopOutcome.ACCEPTED)
        assertEquals(PiStopView(run), requests.view(chosen, state, shown, locked = false))
        assertSame(shown, chosen.route)
        assertEquals(PiActivity.WORKING, shown.snapshot?.activity)
        assertEquals("PC text", shown.snapshot?.draft)
        assertNull(requests.begin(selection(), state, run)) // Reopening does not bypass acceptance.

        requests.observed(chosen, working.copy(stopRevision = null)) // Focus temporarily hides Stop.
        assertNull(requests.begin(chosen, state, run))
        val next = run.copy(revision = "b".repeat(32))
        val nextSnapshot = working.copy(stopRevision = next.revision)
        chosen.route = shown.afterRead(PiChatRead.Available(nextSnapshot))
        requests.observed(chosen, nextSnapshot)
        assertNotNull(requests.begin(chosen, state, next))
    }

    @Test fun lateFailuresStayWithTheOriginatingChatAndOnlyAnExplicitTapCanRetry() {
        val requests = PiStopRequests()
        val chosen = selection()
        val shown = chosen.route as PiPaneRoute.Chat
        val elsewhere = selection(working.copy(instanceId = "another-instance"))
        val otherRun = run.copy(instanceId = "another-instance")
        val otherChat = elsewhere.route as PiPaneRoute.Chat
        for (outcome in listOf(PiStopOutcome.STALE, PiStopOutcome.UNCERTAIN)) {
            val request = checkNotNull(requests.begin(chosen, state, run))
            assertFalse(requests.view(elsewhere, state, otherChat, locked = false).pending)
            assertNull(requests.begin(elsewhere, state, otherRun))
            requests.finish(request, outcome)
            val view = requests.view(chosen, state, shown, locked = false)
            assertEquals(PiStopView(run, enabled = true, outcome = outcome), view)
            assertEquals(PiStopView(otherRun, enabled = true), requests.view(elsewhere, state, otherChat, locked = false))
            assertSame(shown, chosen.route)
        }
    }

    private fun selection(snapshot: PiChatSnapshot = working) = PaneSelection(endpoint, target, "bridge",
        PiPaneRoute.Chat(snapshot.instanceId, snapshot))
}
