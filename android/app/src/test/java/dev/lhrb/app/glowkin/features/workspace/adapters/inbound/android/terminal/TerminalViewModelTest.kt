package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal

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
class TerminalViewModelTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val row = WorkspacePane("window", null, "pane", mode = PaneMode.TERMINAL, workingDirectory = "/home/user")
    private val actions = FakeActions()
    private var viewModel: TerminalViewModel? = null

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        viewModel?.viewModelScope?.cancel()
        Dispatchers.resetMain()
    }

    @Test fun anOpenTerminalRemainsReadableWhenInputIsNotOptedIn() = runTest {
        val model = createViewModel()
        assertEmpty(model.uiState.value)

        publish(terminalPreview(), connection(inputEnabled = false))
        runCurrent()

        val shown = model.uiState.value
        assertNotNull(shown.selectionKey)
        assertEquals("/home/user", shown.workingDirectory)
        assertEquals("old output", shown.output)
        assertEquals(TerminalStatus.LIVE, shown.status)
        assertFalse(shown.showInput)
        assertFalse(shown.canInput)
        model.editDraft(shown, "unexpected edit")
        model.submit(shown)
        model.sendKey(shown, TerminalInputKey.UP)
        assertNoActions()
    }

    @Test fun unavailabilityKeepsOutputAndDraftUntilTheNextSuccessfulPoll() = runTest {
        val live = terminalPreview()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        val pane = requireNotNull(live.terminal)

        publish(live.copy(terminal = pane.copy(status = TerminalStatus.UNAVAILABLE)))
        model.editDraft(shown, "stale edit")
        model.submit(shown)
        model.sendKey(shown, TerminalInputKey.UP)
        assertNoActions()
        runCurrent()

        val unavailable = model.uiState.value
        assertEquals(shown.selectionKey, unavailable.selectionKey)
        assertEquals(TerminalStatus.UNAVAILABLE, unavailable.status)
        assertEquals("old output", unavailable.output)
        assertEquals("echo hello", unavailable.draft)
        assertTrue(unavailable.showInput)
        assertFalse(unavailable.canInput)

        publish(live.copy(terminal = pane.copy(output = "new output")))
        runCurrent()

        val recovered = model.uiState.value
        assertEquals(shown.selectionKey, recovered.selectionKey)
        assertEquals(TerminalStatus.LIVE, recovered.status)
        assertEquals("new output", recovered.output)
        assertEquals("echo hello", recovered.draft)
        assertTrue(recovered.canInput)
        model.submit(recovered)
        assertEquals(listOf(live.selection), actions.submissions)
    }

    @Test fun waitingForPiKeepsTheTerminalDisabledUntilChatReplacesIt() = runTest {
        val live = terminalPreview()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        val closeTarget = requireNotNull(shown.closeTarget)

        val pane = requireNotNull(live.terminal)
        publish(live.copy(terminal = pane.copy(status = TerminalStatus.WAITING_FOR_PI)))
        runCurrent()

        val waiting = model.uiState.value
        assertEquals(shown.selectionKey, waiting.selectionKey)
        assertEquals(TerminalStatus.WAITING_FOR_PI, waiting.status)
        assertEquals("old output", waiting.output)
        assertEquals("echo hello", waiting.draft)
        assertFalse(waiting.canInput)
        model.submit(waiting)
        model.sendKey(waiting, TerminalInputKey.UP)
        assertNoActions()

        val chat = PaneSelection(endpoint, target, "bridge")
        publish(PanePreview(selection = chat, route = chat.route), connection(selectedRow = row.copy(mode = PaneMode.PI)))
        model.editDraft(shown, "stale edit")
        model.submit(shown)
        model.sendKey(shown, TerminalInputKey.UP)
        model.close(shown, closeTarget)
        assertNoActions()
        runCurrent()
        assertEmpty(model.uiState.value)
    }

    @Test fun oldCallbacksCannotActOnAReselectedTerminalWithTheSameIds() = runTest {
        publish(terminalPreview())
        val model = createViewModel()
        val old = model.uiState.value
        val closeTarget = requireNotNull(old.closeTarget)

        val replacement = terminalPreview()
        publish(replacement)
        // Callbacks can arrive before the published selection reaches the screen.
        model.editDraft(old, "stale edit")
        model.submit(old)
        model.sendKey(old, TerminalInputKey.UP)
        model.close(old, closeTarget)
        assertNoActions()
        runCurrent()

        val shown = model.uiState.value
        assertNotEquals(old.selectionKey, shown.selectionKey)
        assertEquals(closeTarget, shown.closeTarget)
        model.close(shown, closeTarget)
        assertEquals(listOf(closeTarget to replacement.selection), actions.closes)
    }

    @Test fun submissionRequiresTheCurrentValidDraftButEditsAndNonEnterKeysDoNot() = runTest {
        val live = terminalPreview()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        val pane = requireNotNull(live.terminal)

        publish(live.copy(terminal = pane.copy(draft = "echo changed")))
        model.submit(shown)
        model.sendKey(shown, TerminalInputKey.ENTER)
        assertNoActions()
        runCurrent()

        model.editDraft(shown, "echo edit")
        model.sendKey(shown, TerminalInputKey.UP)
        assertEquals(listOf(live.selection to "echo edit"), actions.edits)
        assertEquals(listOf(live.selection to TerminalInputKey.UP), actions.keys)
        model.submit(model.uiState.value)
        assertEquals(listOf(live.selection), actions.submissions)

        publish(live.copy(terminal = pane.copy(draft = "one\ntwo")))
        runCurrent()
        val invalid = model.uiState.value
        assertNotNull(invalid.commandError)
        model.submit(invalid)

        publish(live.copy(terminal = pane.copy(draft = "")))
        runCurrent()
        val empty = model.uiState.value
        model.submit(empty)
        model.sendKey(empty, TerminalInputKey.ENTER)
        publish(live)
        model.sendKey(empty, TerminalInputKey.ENTER)

        assertEquals("Neither an invalid nor an empty draft may be submitted", listOf(live.selection), actions.submissions)
        assertEquals(listOf(live.selection to TerminalInputKey.UP, live.selection to TerminalInputKey.ENTER), actions.keys)
    }

    @Test fun anUncertainSendRemainsVisibleWithoutMakingTheCommandReadyToRunAgain() = runTest {
        val live = terminalPreview()
        val pane = requireNotNull(live.terminal)
        publish(live.copy(terminal = pane.copy(status = TerminalStatus.REFRESHING)))
        val model = createViewModel()
        val refreshing = model.uiState.value
        assertEquals(TerminalStatus.REFRESHING, refreshing.status)
        assertFalse(refreshing.canInput)
        model.submit(refreshing)
        assertNoActions()

        publish(live.copy(terminal = pane.afterSend(ChangeOutcome.UNCERTAIN, command = true)))
        runCurrent()
        val completed = model.uiState.value
        assertTrue(completed.canInput)
        assertEquals("", completed.draft)
        assertEquals("Delivery uncertain. Check the terminal before sending again.", completed.sendFeedback)
        model.submit(completed)
        assertNoActions()
    }

    private fun createViewModel() = TerminalViewModel(actions).also { viewModel = it }

    private fun publish(pane: PanePreview, state: WorkspaceState = connection()) {
        actions.presentation.value = WorkspacePresentation(state = state, pane = pane)
    }

    private fun connection(inputEnabled: Boolean = true, selectedRow: WorkspacePane = row) = WorkspaceState(
        endpoint = endpoint,
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot(
            "bridge",
            Workspace.Ready(session, "Workspace", listOf(selectedRow, row.copy(paneId = "sibling"))),
            terminalInputEnabled = inputEnabled,
            closePaneEnabled = true,
        ),
    )

    private fun terminalPreview() = PanePreview(
        selection = PaneSelection(endpoint, target, "bridge", terminal = true),
        terminal = TerminalPane(output = "old output", status = TerminalStatus.LIVE, draft = "echo hello"),
    )

    private fun assertEmpty(shown: TerminalUiState) {
        assertNull(shown.selectionKey)
        assertNull(shown.output)
        assertEquals("", shown.draft)
    }

    private fun assertNoActions() {
        assertEquals(emptyList<Pair<PaneSelection, String>>(), actions.edits)
        assertEquals(emptyList<PaneSelection>(), actions.submissions)
        assertEquals(emptyList<Pair<PaneSelection, TerminalInputKey>>(), actions.keys)
        assertEquals(emptyList<Pair<ClosePaneTarget, PaneSelection?>>(), actions.closes)
    }

    private class FakeActions : TerminalActions {
        override val presentation = MutableStateFlow(WorkspacePresentation())
        val edits = mutableListOf<Pair<PaneSelection, String>>()
        val submissions = mutableListOf<PaneSelection>()
        val keys = mutableListOf<Pair<PaneSelection, TerminalInputKey>>()
        val closes = mutableListOf<Pair<ClosePaneTarget, PaneSelection?>>()

        override fun editTerminalDraft(chosen: PaneSelection, text: String) {
            edits += chosen to text
        }

        override fun submitTerminal(chosen: PaneSelection) {
            submissions += chosen
        }

        override fun sendTerminalKey(chosen: PaneSelection, key: TerminalInputKey) {
            keys += chosen to key
        }

        override fun closePane(target: ClosePaneTarget, chosen: PaneSelection?) {
            closes += target to chosen
        }
    }
}
