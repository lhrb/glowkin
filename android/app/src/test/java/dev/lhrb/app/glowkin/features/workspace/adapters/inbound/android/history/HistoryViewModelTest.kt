package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.history

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspacePresentation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModelTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PiWorkspaceTarget(endpoint, PaneTarget(session, "window", "pane"), "bridge", "pi")
    private val connection = WorkspaceState(
        endpoint = endpoint,
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot("bridge", Workspace.Ready(session, "Workspace", listOf(WorkspacePane("window", "Agent", "pane")))),
    )
    private val snapshot = PiHistorySnapshot(
        revision = "tree",
        currentId = "leaf",
        nodes = listOf(PiHistoryNode("root", null, "Start"), PiHistoryNode("leaf", "root", "Latest")),
        navigation = null,
    )
    private val actions = FakeActions()
    private lateinit var model: HistoryViewModel

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun failedReadCanBeRetriedAndAnEmptyTreeIsAvailable() = runTest {
        val pane = livePane()
        publish(pane)
        model = HistoryViewModel(actions)
        backgroundScope.launch { model.uiState.collect {} }
        runCurrent()
        val chosen = checkNotNull(pane.selection)

        model.open(model.uiState.value)
        runCurrent()
        assertEquals(listOf(Triple(chosen, target, false)), actions.refreshes)
        assertTrue(model.uiState.value.loading)
        assertEquals("Reading history…", model.uiState.value.notice)
        assertNull(model.uiState.value.refreshLabel)

        publish(pane.copy(history = PiHistory(notice = PiHistoryNotice.UNAVAILABLE)))
        runCurrent()
        val failed = model.uiState.value
        assertFalse(failed.loading)
        assertEquals("Couldn’t read history. Refresh to try again.", failed.notice)
        assertEquals("Refresh history", failed.refreshLabel)
        assertNull(failed.snapshot)

        model.refresh(failed)
        runCurrent()
        assertEquals(listOf(Triple(chosen, target, false), Triple(chosen, target, true)), actions.refreshes)
        assertTrue(model.uiState.value.loading)

        val empty = PiHistorySnapshot("empty", null, emptyList(), null)
        publish(pane.copy(history = PiHistory(snapshot = empty)))
        runCurrent()
        assertFalse(model.uiState.value.loading)
        assertEquals(empty, model.uiState.value.snapshot)
    }

    @Test fun confirmedContinuationSurvivesCollectorAndForegroundReplacementUntilAcknowledged() = runTest {
        val pane = livePane().copy(history = PiHistory(snapshot = snapshot))
        publish(pane)
        model = HistoryViewModel(actions)
        val collector = backgroundScope.launch { model.uiState.collect {} }
        runCurrent()

        val shown = model.uiState.value
        assertTrue(shown.canContinue)
        model.continueFrom(shown, "root", summarize = true)
        val move = Navigation(checkNotNull(pane.selection), target, snapshot, "root", true)
        assertEquals(listOf(move), actions.moves)
        runCurrent()
        val pending = model.uiState.value
        assertTrue(pending.loading)
        assertFalse(pending.canContinue)
        assertNull(pending.continuation)
        model.continueFrom(shown, "root", summarize = true)
        assertEquals(listOf(move), actions.moves)
        collector.cancel()

        // The adapter confirms the move with no UI collector, then drops the old tree on foreground invalidation.
        val confirmed = PiHistory(snapshot.copy(revision = "moved", currentId = "root"), notice = PiHistoryNotice.SUCCEEDED)
        publish(pane.copy(history = confirmed, historyContinuation = target))
        runCurrent()
        val replacement = livePane(pause = PiChatPause.UNAVAILABLE).copy(historyContinuation = target)
        publish(replacement)
        val resumedStates = mutableListOf<HistoryUiState>()
        backgroundScope.launch { model.uiState.collect { resumedStates += it } }
        runCurrent()

        val chosen = checkNotNull(replacement.selection)
        val resumed = resumedStates.last()
        assertSame(chosen.uiKey, resumed.selectionKey)
        assertNull(resumed.target)
        assertEquals(target, resumed.continuation)
        assertTrue(actions.acknowledgements.isEmpty())

        assertTrue(model.acknowledgeContinuation(resumed))
        runCurrent()
        assertNull(resumedStates.last().continuation)
        assertEquals(listOf(chosen to target), actions.acknowledgements)
        assertEquals(listOf(move), actions.moves)
        assertTrue(actions.refreshes.isEmpty())
    }

    @Test fun callbacksCannotActOnAReplacementSelectionOrADifferentPiInstance() = runTest {
        val history = PiHistory(snapshot = snapshot)
        publish(livePane().copy(history = history))
        model = HistoryViewModel(actions)
        backgroundScope.launch { model.uiState.collect {} }
        runCurrent()

        val staleSelection = model.uiState.value
        val replacement = livePane().copy(history = history)
        publish(replacement)
        // Presentation can change before the rendered state catches up.
        invokeHistoryActions(staleSelection)
        assertTrue("Replaced selection requested a read", actions.refreshes.isEmpty())
        assertTrue("Replaced selection requested a move", actions.moves.isEmpty())
        runCurrent()

        val staleInstance = model.uiState.value
        publish(replacement.copy(historyContinuation = target))
        runCurrent()
        val staleContinuation = model.uiState.value
        assertEquals(target, staleContinuation.continuation)

        val otherPi = livePane(selection = checkNotNull(replacement.selection), instanceId = "other-pi")
        publish(otherPi.copy(history = history, historyContinuation = target))
        invokeHistoryActions(staleInstance)
        assertFalse(model.acknowledgeContinuation(staleContinuation))
        runCurrent()

        assertEquals("other-pi", model.uiState.value.instanceId)
        assertNull(model.uiState.value.continuation)
        assertTrue("Previous Pi instance requested a read", actions.refreshes.isEmpty())
        assertTrue("Previous Pi instance requested a move", actions.moves.isEmpty())
        assertTrue("Previous Pi instance acknowledged a continuation", actions.acknowledgements.isEmpty())
    }

    private fun invokeHistoryActions(shown: HistoryUiState) {
        model.open(shown)
        model.refresh(shown)
        model.continueFrom(shown, "root", summarize = false)
    }

    private fun publish(pane: PanePreview) {
        actions.presentation.value = WorkspacePresentation(state = connection, pane = pane)
    }

    private fun livePane(
        selection: PaneSelection = PaneSelection(endpoint, target.pane, target.bridgeRevision),
        instanceId: String = target.instanceId,
        pause: PiChatPause? = null,
    ): PanePreview {
        val chat = PiChatSnapshot(instanceId, "draft", "", emptyList(), null, PiActivity.IDLE, queued = false, inputEnabled = true)
        val route = PiPaneRoute.Chat(instanceId, chat, pause = pause)
        selection.route = route
        val frame = PiDraftFrame(instanceId, chat.draftRevision, "", editable = true, sendable = false)
        val link = if (pause == null) DraftLink.LIVE else DraftLink.DISCONNECTED
        return PanePreview(selection, route, PiDraftView(link, frame, pending = null, recovery = null))
    }

    private data class Navigation(
        val selection: PaneSelection,
        val target: PiWorkspaceTarget,
        val snapshot: PiHistorySnapshot,
        val nodeId: String,
        val summarize: Boolean,
    )

    private class FakeActions : HistoryActions {
        override val presentation = MutableStateFlow(WorkspacePresentation())
        val refreshes = mutableListOf<Triple<PaneSelection, PiWorkspaceTarget, Boolean>>()
        val moves = mutableListOf<Navigation>()
        val acknowledgements = mutableListOf<Pair<PaneSelection, PiWorkspaceTarget>>()

        override fun refreshPiHistory(chosen: PaneSelection, target: PiWorkspaceTarget, checkAgain: Boolean) {
            refreshes += Triple(chosen, target, checkAgain)
            val current = presentation.value
            presentation.value = current.copy(pane = current.pane.copy(history = PiHistory(reading = true)))
        }

        override fun navigatePiHistory(chosen: PaneSelection, target: PiWorkspaceTarget, shown: PiHistorySnapshot, nodeId: String, summarize: Boolean) {
            moves += Navigation(chosen, target, shown, nodeId, summarize)
            val current = presentation.value
            val pending = PiHistory(snapshot = shown, operationId = "move", reading = true)
            presentation.value = current.copy(pane = current.pane.copy(history = pending))
        }

        override fun acknowledgeHistoryContinuation(chosen: PaneSelection, target: PiWorkspaceTarget) {
            acknowledgements += chosen to target
            val current = presentation.value
            presentation.value = current.copy(pane = current.pane.copy(historyContinuation = null))
        }
    }
}
