package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspacePresentation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChangesViewModelTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PiWorkspaceTarget(endpoint, PaneTarget(session, "window", "pane"), "bridge", "pi")
    private val connection = WorkspaceState(
        endpoint = endpoint,
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot("bridge", Workspace.Ready(session, "Workspace", listOf(WorkspacePane("window", "Agent", "pane")))),
    )
    private val file = GitChangedFile("README.md", listOf("+Updated"))
    private val paths = setOf(file.path)
    private val message = "Update README"
    private val snapshot = GitChangesSnapshot("/worktree", "main", "revision", listOf(file))
    private val ready = PiGitChanges(target, snapshot).select(snapshot, paths).copy(message = message)
    private val actions = FakeActions()
    private lateinit var model: ChangesViewModel
    private var collector: Job? = null
    private val state get() = model.uiState.value

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        stopModel()
        Dispatchers.resetMain()
    }

    @Test fun failedReadRequiresExplicitRetryAndAnEmptyReadIsAvailable() = runTest {
        publish(livePane())
        startModel()
        assertTrue(state.needsRead)
        model.open(state)
        runCurrent()
        assertEquals(listOf(target), actions.refreshes)
        assertTrue(state.loading)
        assertFalse(state.canRefresh)

        actions.update { it.afterRefresh(GitChangesRead.Failed(GitChangesFailure.UNAVAILABLE)) }
        runCurrent()
        val failed = state
        assertFalse(failed.loading)
        assertNull(failed.snapshot)
        assertFalse(failed.readError.isNullOrBlank())
        assertFalse(failed.needsRead)
        assertTrue(failed.canRefresh)
        model.open(failed)
        runCurrent()
        assertEquals("Opening after a read error must not retry", listOf(target), actions.refreshes)

        model.refresh(failed)
        runCurrent()
        assertEquals(listOf(target, target), actions.refreshes)
        assertTrue(state.loading)
        val empty = GitChangesSnapshot("/worktree", "main", "empty", emptyList())
        actions.update { it.afterRefresh(GitChangesRead.Available(empty)) }
        runCurrent()
        assertSame(empty, state.snapshot)
        assertTrue(state.files.isEmpty())
        assertFalse(state.loading)
        assertNull(state.readError)
        assertFalse(state.canCommit)
        assertFalse(state.needsRead)
        model.open(state)
        runCurrent()
        assertEquals("An empty read is still a completed read", listOf(target, target), actions.refreshes)
    }

    @Test fun failedCommitRequiresAReadAndNewSelectionEvenWhenContentsMatch() = runTest {
        publish(livePane().copy(changes = PiGitChanges(target, snapshot)))
        startModel()
        assertEquals(listOf(file), state.files)
        assertTrue(state.canEditMessage)
        model.selectPaths(state, paths)
        runCurrent()
        assertEquals(paths, state.checkedPaths)
        assertFalse(state.canCommit)
        model.editMessage(state, message)
        runCurrent()
        val reviewed = state
        assertEquals(message, reviewed.message)
        assertTrue(reviewed.canCommit)
        model.commit(reviewed)
        runCurrent()
        assertEquals(listOf(target), actions.commits.map { it.first })
        assertSame(snapshot, actions.commits.single().second)
        assertTrue(state.loading)
        assertNull(state.snapshot)
        assertTrue(state.checkedPaths.isEmpty())
        assertFalse(state.canCommit)
        model.commit(reviewed)
        runCurrent()
        assertEquals("Committing consumes the reviewed snapshot", 1, actions.commits.size)

        actions.update { it.afterCommit(GitChangesFailure.REJECTED) }
        runCurrent()
        val failed = state
        assertFalse(failed.commitOutcome.isNullOrBlank())
        startModel()
        assertEquals(failed.commitOutcome, state.commitOutcome)
        assertEquals(message, state.message)
        assertFalse(state.canCommit)
        model.open(state)
        model.commit(reviewed)
        runCurrent()
        assertTrue(actions.refreshes.isEmpty())
        assertEquals(1, actions.commits.size)

        model.refresh(state)
        runCurrent()
        assertEquals(listOf(target), actions.refreshes)
        assertTrue(state.loading)
        val fresh = GitChangesSnapshot(snapshot.worktree, snapshot.branch, snapshot.revision, snapshot.files)
        actions.update { it.afterRefresh(GitChangesRead.Available(fresh)) }
        runCurrent()
        assertSame(fresh, state.snapshot)
        assertTrue(state.checkedPaths.isEmpty())
        assertFalse(state.canCommit)
        model.selectPaths(state, paths)
        runCurrent()
        assertTrue(state.canCommit)
        model.commit(reviewed)
        runCurrent()
        assertEquals("Same contents do not make an old review current", 1, actions.commits.size)
        model.commit(state)
        runCurrent()
        assertEquals(2, actions.commits.size)
        assertSame(fresh, actions.commits.last().second)
    }

    @Test fun successfulCommitSurvivesRecreationAndOpenReadsWithoutReplayingCommit() = runTest {
        publish(livePane().copy(changes = ready))
        startModel()
        val reviewed = state
        model.commit(reviewed)
        runCurrent()
        stopModel()
        actions.update { it.afterCommit(null) }
        startModel()

        val completed = state
        assertFalse(completed.commitOutcome.isNullOrBlank())
        assertEquals("", completed.message)
        assertFalse(completed.canCommit)
        assertTrue(completed.needsRead)
        model.open(completed)
        runCurrent()
        assertTrue(state.loading)
        assertEquals(completed.commitOutcome, state.commitOutcome)
        model.open(completed)
        actions.update { it.afterRefresh(GitChangesRead.Available(GitChangesSnapshot("/worktree", "main", "updated", emptyList()))) }
        runCurrent()
        assertEquals(completed.commitOutcome, state.commitOutcome)
        assertFalse(state.needsRead)
        model.open(state)
        model.commit(reviewed)
        runCurrent()
        assertEquals(listOf(target), actions.refreshes)
        assertEquals(1, actions.commits.size)
    }

    @Test fun commitCannotActOnAReplacementSelectionOrADifferentPiInstance() = runTest {
        publish(livePane().copy(changes = ready))
        startModel()
        val replaced = state
        assertTrue(replaced.canCommit)
        val replacement = livePane().copy(changes = ready)
        publish(replacement)
        // Presentation can change before the rendered state catches up.
        model.commit(replaced)
        runCurrent()
        assertTrue("Replaced selection delegated a commit", actions.commits.isEmpty())

        val previousInstance = state
        assertTrue(previousInstance.canCommit)
        val other = target.copy(instanceId = "other-pi")
        publish(livePane(checkNotNull(replacement.selection), other.instanceId).copy(changes = ready.copy(target = other)))
        model.commit(previousInstance)
        runCurrent()
        assertEquals(other, state.target)
        assertTrue("Previous Pi instance delegated a commit", actions.commits.isEmpty())
    }

    private fun TestScope.startModel() {
        stopModel()
        model = ChangesViewModel(actions)
        collector = backgroundScope.launch { model.uiState.collect {} }
        runCurrent()
    }

    private fun stopModel() {
        collector?.cancel()
        if (::model.isInitialized) model.viewModelScope.cancel()
    }

    private fun publish(pane: PanePreview) {
        actions.presentation.value = WorkspacePresentation(state = connection, pane = pane)
    }

    private fun livePane(
        selection: PaneSelection = PaneSelection(endpoint, target.pane, target.bridgeRevision),
        instanceId: String = target.instanceId,
    ): PanePreview {
        val chat = PiChatSnapshot(instanceId, "draft", "", emptyList(), null, PiActivity.IDLE, queued = false, inputEnabled = true)
        val route = PiPaneRoute.Chat(instanceId, chat)
        selection.route = route
        val frame = PiDraftFrame(instanceId, chat.draftRevision, "", editable = true, sendable = false)
        return PanePreview(selection, route, PiDraftView(DraftLink.LIVE, frame, pending = null, recovery = null))
    }

    private class FakeActions : ChangesActions {
        override val presentation = MutableStateFlow(WorkspacePresentation())
        val refreshes = mutableListOf<PiWorkspaceTarget>()
        val commits = mutableListOf<Pair<PiWorkspaceTarget, GitChangesSnapshot>>()

        fun update(transform: (PiGitChanges) -> PiGitChanges) {
            val current = presentation.value
            presentation.value = current.copy(pane = current.pane.copy(changes = transform(checkNotNull(current.pane.changes))))
        }

        override fun refreshGitChanges(target: PiWorkspaceTarget) {
            refreshes += target
            val current = presentation.value
            val pending = (current.pane.changes ?: PiGitChanges(target)).refreshing()
            presentation.value = current.copy(pane = current.pane.copy(changes = pending))
        }

        override fun selectGitPaths(target: PiWorkspaceTarget, shown: GitChangesSnapshot, paths: Set<String>) =
            update { it.select(shown, paths) }

        override fun editGitMessage(target: PiWorkspaceTarget, message: String) = update { it.copy(message = message) }

        override fun commitGitChanges(target: PiWorkspaceTarget, shown: GitChangesSnapshot) {
            commits += target to shown
            update { if (it.commit(shown) != null) it.committing() else it }
        }
    }
}
