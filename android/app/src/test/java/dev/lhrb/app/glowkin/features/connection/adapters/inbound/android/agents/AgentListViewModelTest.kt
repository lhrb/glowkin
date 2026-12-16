package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents

import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.PaneMode
import dev.lhrb.app.glowkin.features.connection.domain.PaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.SessionTarget
import dev.lhrb.app.glowkin.features.connection.domain.Snapshot
import dev.lhrb.app.glowkin.features.connection.domain.Workspace
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceFolder
import dev.lhrb.app.glowkin.features.connection.domain.WorkspacePane
import dev.lhrb.app.glowkin.features.connection.domain.closePaneTarget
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentListViewModelTest {
    private val session = SessionTarget("session", "generation")
    private val agent = WorkspacePane("window", "Agent", "agent", folder = WorkspaceFolder("project", "Project"))
    private val terminal = WorkspacePane("window", null, "terminal", mode = PaneMode.TERMINAL)
    private val actions = FakeActions()
    private var viewModel: AgentListViewModel? = null

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        viewModel?.viewModelScope?.cancel()
        Dispatchers.resetMain()
    }

    @Test fun initializesFromCurrentLoadingResultAndUpdatesToEmptyWithoutCollectors() = runTest {
        val loading = WorkspaceState(status = ConnectionStatus.CONNECTING)
        val model = createViewModel(loading)

        val initial = model.uiState.value
        val reconnect = "No agent list. Open Settings → Connection to reconnect."
        assertEquals(ConnectionStatus.CONNECTING, initial.connection.status)
        assertEquals(reconnect, initial.agentsGuidance)
        assertEquals(reconnect, initial.terminalsGuidance)
        assertFalse(initial.canRefresh)

        val empty = ready(emptyList())
        actions.agentListResult.value = AgentListResult(connection = empty)
        runCurrent()

        val loaded = model.uiState.value
        val guidance = "No agents or terminals found. Check the tmux session on the PC."
        assertEquals(empty, loaded.connection)
        assertEquals(guidance, loaded.agentsGuidance)
        assertEquals(guidance, loaded.terminalsGuidance)
        assertTrue(loaded.canRefresh)
    }

    @Test fun failedRefreshKeepsStaleEntriesAndRetryWaitsForANewResult() = runTest {
        val connected = ready()
        val model = createViewModel(connected)
        actions.agentListResult.value = AgentListResult(connection = connected.copy(
            status = ConnectionStatus.DISCONNECTED,
            stale = true,
            error = ConnectionError.UNREACHABLE,
        ))
        runCurrent()

        val failed = model.uiState.value
        assertTrue(failed.connection.stale)
        assertEquals(ConnectionError.UNREACHABLE, failed.connection.error)
        assertEquals(listOf(agent, terminal), (failed.connection.snapshot?.workspace as? Workspace.Ready)?.panes)
        assertTrue(failed.canRefresh)

        model.retry()
        runCurrent()

        assertEquals(1, actions.retryCalls)
        assertEquals(failed, model.uiState.value)

        actions.agentListResult.value = AgentListResult(connection = connected)
        runCurrent()

        assertEquals(connected, model.uiState.value.connection)
    }

    @Test fun mutationDisablesRefreshAndPublishedResultsDriveFeedback() = runTest {
        val connected = ready()
        val model = createViewModel(connected)
        actions.agentListResult.value = AgentListResult(connection = connected, mutating = true)
        runCurrent()

        assertTrue(model.uiState.value.mutating)
        assertFalse(model.uiState.value.canRefresh)
        assertNull(model.uiState.value.launchMessage)

        val error = "Could not save the connection."
        actions.agentListResult.value = AgentListResult(connection = connected, actionError = error)
        runCurrent()

        assertFalse(model.uiState.value.mutating)
        assertTrue(model.uiState.value.canRefresh)
        assertEquals(error, model.uiState.value.actionError)
        assertNull(model.uiState.value.launchMessage)

        actions.agentListResult.value = AgentListResult(connection = connected.copy(feedback = connected.feedback.copy(startAgentOutcome = ChangeOutcome.APPLIED)))
        runCurrent()

        assertNull(model.uiState.value.actionError)
        assertEquals("Agent launch requested.", model.uiState.value.launchMessage)
    }

    @Test fun paneActionsForwardDisplayedTargetsAfterTheLatestSnapshotChanges() = runTest {
        val connected = ready()
        val model = createViewModel(connected)
        val shown = model.uiState.value
        val paneTarget = requireNotNull(connected.chatTarget(agent))
        val closeTarget = requireNotNull(connected.closePaneTarget(terminal))

        val latest = connected.copy(snapshot = connected.snapshot!!.copy(revision = "new revision"))
        actions.agentListResult.value = AgentListResult(connection = latest)
        runCurrent()
        assertEquals(latest, model.uiState.value.connection)

        model.startAgent(shown, agent)
        assertEquals(listOf(connected to agent), actions.starts)

        assertFalse(model.selectPane(shown, paneTarget))
        actions.selectionAccepted = true
        assertTrue(model.selectPane(shown, paneTarget))
        assertEquals(listOf(connected to paneTarget, connected to paneTarget), actions.selections)

        model.closePane(closeTarget)
        assertEquals(listOf(closeTarget), actions.closes)
    }

    private fun createViewModel(connection: WorkspaceState): AgentListViewModel {
        actions.agentListResult.value = AgentListResult(connection = connection)
        return AgentListViewModel(actions).also { viewModel = it }
    }

    private fun ready(panes: List<WorkspacePane> = listOf(agent, terminal)) = WorkspaceState(
        endpoint = Endpoint.parse("localhost", 8080),
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot(
            revision = "revision",
            workspace = Workspace.Ready(session, "Workspace", panes),
            startAgentEnabled = true,
            closePaneEnabled = true,
        ),
    )

    private class FakeActions : AgentListActions {
        override val agentListResult = MutableStateFlow(AgentListResult())
        var retryCalls = 0
        val starts = mutableListOf<Pair<WorkspaceState, WorkspacePane>>()
        val selections = mutableListOf<Pair<WorkspaceState, PaneTarget>>()
        val closes = mutableListOf<ClosePaneTarget>()
        var selectionAccepted = false

        override fun retry() {
            retryCalls++
        }

        override fun startAgent(shown: WorkspaceState, anchor: WorkspacePane) {
            starts += shown to anchor
        }

        override fun selectPane(shown: WorkspaceState, target: PaneTarget): Boolean {
            selections += shown to target
            return selectionAccepted
        }

        override fun closePane(target: ClosePaneTarget) {
            closes += target
        }
    }
}
