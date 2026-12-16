package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspacePresentation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiChatReopen
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiNewSessionTransition
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiStopView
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
class ChatViewModelTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val instance = "a".repeat(32)
    private val row = WorkspacePane(target.windowId, "Agent", target.paneId, mode = PaneMode.PI, piInstanceId = instance)
    private val sibling = WorkspacePane(target.windowId, null, "sibling", mode = PaneMode.TERMINAL)
    private val workspace = Workspace.Ready(session, "Workspace", listOf(row, sibling))
    private val inventory = Snapshot("bridge", workspace, closePaneEnabled = true)
    private val connection = WorkspaceState(endpoint = endpoint, status = ConnectionStatus.CONNECTED, snapshot = inventory)
    private val closeTarget = ClosePaneTarget(endpoint, target, "bridge", instance, ClosePaneImpact.PANE)
    private val draft = PiSendDraft(PiDraftBasis(instance, "draft", "Review this change"), "send")
    private val snapshot = PiChatSnapshot(
        instanceId = draft.basis.instanceId,
        draftRevision = draft.basis.revision,
        draft = draft.basis.text,
        messages = listOf(ChatMessage("1", ChatRole.ASSISTANT, "What should I review?", tool = null)),
        subagents = null,
        activity = PiActivity.IDLE,
        queued = false,
        inputEnabled = true,
        sendEpoch = draft.epoch,
    )
    private val actions = FakeActions()
    private val models = mutableListOf<ChatViewModel>()

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        models.forEach { it.viewModelScope.cancel() }
        Dispatchers.resetMain()
    }

    @Test fun checkingBecomesLiveAndTemporaryUnavailabilityKeepsOnlyTheTranscriptUntilRecovery() = runTest {
        val checking = PiPaneRoute.Chat()
        val selection = PaneSelection(endpoint, target, "bridge", checking)
        publish(PanePreview(selection, checking))
        val model = createViewModel()

        assertEquals("Checking for Pi…", model.uiState.value.status?.title)
        assertEquals("Agent", model.uiState.value.header.title)
        assertNull(model.uiState.value.header.closeTarget)
        assertNull(model.uiState.value.transcript)

        val working = snapshot.copy(activity = PiActivity.WORKING)
        val live = livePane(working, selection)
        publish(live)
        runCurrent()

        val messages = listOf(PiChatMessage("1", PiChatRole.ASSISTANT, "What should I review?"))
        assertNull(model.uiState.value.status)
        assertEquals(messages, model.uiState.value.transcript?.messages)
        assertEquals(PiActivity.WORKING, model.uiState.value.transcript?.activity)

        publish(live.copy(route = live.chat?.copy(pause = PiChatPause.UNAVAILABLE)))
        runCurrent()

        assertEquals(messages, model.uiState.value.transcript?.messages)
        assertNull(model.uiState.value.transcript?.activity)
        assertEquals("Pi conversation unavailable", model.uiState.value.transcript?.notice)

        val next = ChatMessage("2", ChatRole.ASSISTANT, "The review is complete.", tool = null)
        publish(livePane(snapshot.copy(messages = snapshot.messages + next), selection))
        runCurrent()

        assertEquals(messages + PiChatMessage("2", PiChatRole.ASSISTANT, next.text), model.uiState.value.transcript?.messages)
        assertEquals(PiActivity.IDLE, model.uiState.value.transcript?.activity)
        assertNull(model.uiState.value.transcript?.notice)

        publish(PanePreview(selection, PiPaneRoute.Exited))
        runCurrent()

        assertEquals("Pi exited", model.uiState.value.status?.title)
        assertNull(model.uiState.value.transcript)
    }

    @Test fun editorReadsRecentEditsBeforeUiStateCatchesUpAndKeepsTypingOffline() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        val latest = "Review this change, please."
        publish(live.copy(draft = checkNotNull(live.draft).copy(pending = latest)))
        assertEquals(draft.basis.text, shown.transcript?.draft)
        assertEquals(latest, model.currentDraftText(shown))

        publish(live.copy(draft = PiDraftView(DraftLink.DISCONNECTED, null, null, latest)))
        runCurrent()
        val offline = checkNotNull(model.uiState.value.transcript)
        assertEquals(latest, offline.draft)
        assertTrue(offline.canEdit)
        assertTrue(offline.draftOffline)
        assertNull(offline.sendable)
        assertNull(offline.recoveryBasis)
    }

    @Test fun recreatingTheViewModelKeepsAnUnconfirmedSendWithoutReplayingIt() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        assertTrue(model.send(model.uiState.value))

        val unconfirmed = PiSendNotice.Unconfirmed(PiSendAttempt(draft, lastMessageId = "1"))
        publish(live.copy(sendNotice = unconfirmed))
        runCurrent()
        assertEquals(unconfirmed, model.uiState.value.sendNotice)
        model.viewModelScope.cancel()

        val recreated = createViewModel()
        runCurrent()

        assertEquals(unconfirmed, recreated.uiState.value.sendNotice)
        assertEquals(listOf(Triple(live.selection, draft, null)), actions.sends)
    }

    @Test fun aSendCallbackCannotTargetAReplacementSelectionOfTheSamePane() = runTest {
        publish(livePane())
        val model = createViewModel()
        val old = model.uiState.value

        val replacement = livePane()
        publish(replacement)

        // The adapter can replace the selection before the displayed state updates.
        assertFalse(model.send(old))
        assertTrue(actions.sends.isEmpty())
        runCurrent()
        assertTrue(model.send(model.uiState.value))
        assertEquals(listOf(Triple(replacement.selection, draft, null)), actions.sends)
    }

    @Test fun aFailedReopenCanBeRetriedExplicitly() = runTest {
        val selection = PaneSelection(
            endpoint, target, "bridge", reopenRead = true,
            sessionChange = PiNewSessionTransition(PiNewSessionOutcome.ACCEPTED),
        )
        val failed = PanePreview(
            selection = selection,
            route = PiPaneRoute.Chat(pause = PiChatPause.UNAVAILABLE),
            chatReopen = PiChatReopen.FAILED,
            newSessionOutcome = PiNewSessionOutcome.ACCEPTED,
        )
        publish(failed)
        val model = createViewModel()
        runCurrent()
        assertTrue(model.uiState.value.canReopen)
        assertTrue(actions.reopens.isEmpty())

        model.reopen(model.uiState.value)
        assertEquals(listOf(selection), actions.reopens)
    }

    @Test fun commandDiscoveryFailureAndRetryUpdateStateWithoutAConnectionPoll() = runTest {
        val requests = mutableListOf<PiCommandComposer.Discovery>()
        val commands = PiComposerCommands(list = { _, request -> requests += request }, run = { error("Unexpected command send") })
        publish(livePane().copy(commands = commands))
        val model = createViewModel()

        model.commandCallbacks(model.uiState.value).browse()
        runCurrent()
        assertTrue(model.uiState.value.commands?.loading == true)
        commands.listed(requests.single(), PiCommandList.Failed(PiCommandFailure.UNAVAILABLE))
        runCurrent()
        assertEquals(PiCommandFailure.UNAVAILABLE, model.uiState.value.commands?.listFailure)

        model.commandCallbacks(model.uiState.value).refresh()
        val command = PiCommand("review", PiCommandKind.PROMPT, "Review the changes")
        assertEquals(2, requests.size)
        commands.listed(requests.last(), PiCommandList.Available(PiCommandCatalog("catalog", listOf(command))))
        runCurrent()
        assertEquals(listOf(command), model.uiState.value.commands?.matches)
        assertNull(model.uiState.value.commands?.listFailure)
    }

    @Test fun closeNoticeSurvivesReconciliationAndExitWithoutReplayingTheClose() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        assertEquals("Agent", shown.header.title)
        assertEquals(closeTarget, shown.header.closeTarget)
        model.close(shown, closeTarget)

        val uncertain = connection.copy(
            needsReconciliation = true,
            feedback = WorkspaceFeedback(closePaneResult = ClosePaneResult(closeTarget, ChangeOutcome.UNCERTAIN)),
        )
        publish(live, uncertain)
        model.close(shown, closeTarget)
        runCurrent()
        assertNull(model.uiState.value.header.closeTarget)
        assertEquals("Close not confirmed. Wait for a fresh pane list and check the PC before trying again.",
            model.uiState.value.header.closeNotice)

        publish(live, uncertain.copy(needsReconciliation = false))
        runCurrent()
        assertEquals(closeTarget, model.uiState.value.header.closeTarget)
        assertEquals("Close not confirmed. Check the pane list and the PC before trying again.",
            model.uiState.value.header.closeNotice)

        publish(live.copy(route = PiPaneRoute.Exited), connection.copy(
            feedback = WorkspaceFeedback(closePaneResult = ClosePaneResult(closeTarget, ChangeOutcome.APPLIED)),
        ))
        runCurrent()
        assertNull(model.uiState.value.header.closeTarget)
        assertEquals("Pane closed.", model.uiState.value.header.closeNotice)
        assertEquals(listOf(closeTarget to live.selection), actions.closes)
    }

    @Test fun closeNoticeIsScopedToTheSelectedPaneAndKnownInstance() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        val otherEndpoint = Endpoint.parse("localhost", 8081)
        for (unrelated in listOf(
            closeTarget.copy(endpoint = otherEndpoint),
            closeTarget.copy(pane = target.copy(paneId = sibling.paneId)),
            closeTarget.copy(bridgeRevision = "restarted"),
            closeTarget.copy(instanceId = "b".repeat(32)),
        )) {
            publish(live, connection.copy(feedback = WorkspaceFeedback(closePaneResult = ClosePaneResult(unrelated, ChangeOutcome.REJECTED))))
            runCurrent()
            assertNull(model.uiState.value.header.closeNotice)
        }
        publish(live, connection.copy(endpoint = otherEndpoint))
        runCurrent()
        assertEquals("Pi conversation", model.uiState.value.header.title)
        assertNull(model.uiState.value.header.closeTarget)
    }

    @Test fun staleConfirmationCannotCloseAChangedRouteOrTheFinalPane() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        val shown = model.uiState.value
        val replacement = livePane()
        val newInstance = "b".repeat(32)
        val changedInventory = inventory.copy(workspace = workspace.copy(panes = listOf(
            row.copy(piInstanceId = newInstance), sibling,
        )))
        val finalInventory = inventory.copy(workspace = workspace.copy(panes = listOf(row)))
        val current = actions.presentation.value
        for (changed in listOf(
            current.copy(pane = replacement),
            current.copy(state = connection.copy(endpoint = Endpoint.parse("localhost", 8081))),
            current.copy(state = connection.copy(snapshot = inventory.copy(revision = "restarted"))),
            current.copy(state = connection.copy(snapshot = changedInventory)),
            current.copy(state = connection.copy(snapshot = finalInventory)),
            current.copy(state = connection.copy(stale = true)),
        )) {
            actions.presentation.value = changed
            // Confirm before the next UI emission.
            model.close(shown, closeTarget)
        }
        publish(live, connection.copy(snapshot = finalInventory))
        runCurrent()
        val finalPane = model.uiState.value
        val finalTarget = closeTarget.copy(impact = ClosePaneImpact.FINAL_PANE)
        assertEquals(finalTarget, finalPane.header.closeTarget)
        model.close(finalPane, finalTarget)

        val switched = livePane(snapshot.copy(instanceId = newInstance), requireNotNull(live.selection))
        publish(switched, connection.copy(snapshot = changedInventory))
        model.close(shown, closeTarget)
        assertTrue(actions.closes.isEmpty())
        runCurrent()
        assertEquals(closeTarget.copy(instanceId = newInstance), model.uiState.value.header.closeTarget)
    }

    @Test fun closeWaitsForBridgeAndChatMutations() = runTest {
        val live = livePane()
        publish(live)
        val model = createViewModel()
        val ready = model.uiState.value
        val current = actions.presentation.value
        val changes = PiGitChanges(PiWorkspaceTarget(endpoint, target, "bridge", instance), request = GitChangesRequest.COMMIT)
        for (busy in listOf(
            current.copy(busy = true),
            current.copy(pane = live.copy(draft = live.draft?.copy(pending = "Edit"))),
            current.copy(pane = live.copy(stop = PiStopView(pending = true))),
            current.copy(pane = live.copy(changes = changes)),
        )) {
            actions.presentation.value = busy
            model.close(ready, closeTarget)
            runCurrent()
            assertTrue(model.uiState.value.header.closeBusy)
            assertEquals(closeTarget, model.uiState.value.header.closeTarget)
        }
        val busy = model.uiState.value
        publish(live)
        model.close(busy, closeTarget)
        assertTrue(actions.closes.isEmpty())
        runCurrent()
        model.close(model.uiState.value, closeTarget)
        assertEquals(listOf(closeTarget to live.selection), actions.closes)
    }

    private fun createViewModel() = ChatViewModel(actions).also { models += it }

    private fun publish(pane: PanePreview, state: WorkspaceState = connection) {
        actions.presentation.value = WorkspacePresentation(state = state, pane = pane)
    }

    private fun livePane(
        chat: PiChatSnapshot = snapshot,
        selection: PaneSelection = PaneSelection(endpoint, target, "bridge"),
    ): PanePreview {
        val route = PiPaneRoute.Chat(chat.instanceId, chat)
        selection.route = route
        val frame = PiDraftFrame(chat.instanceId, chat.draftRevision, chat.draft, editable = true, sendable = chat.activity == PiActivity.IDLE)
        return PanePreview(selection, route, PiDraftView(DraftLink.LIVE, frame, pending = null, recovery = null))
    }

    private class FakeActions : ChatActions {
        override val presentation = MutableStateFlow(WorkspacePresentation())
        val sends = mutableListOf<Triple<PaneSelection, PiSendDraft, PiSendAttempt?>>()
        val reopens = mutableListOf<PaneSelection>()
        val closes = mutableListOf<Pair<ClosePaneTarget, PaneSelection?>>()

        override fun closePane(target: ClosePaneTarget, chosen: PaneSelection?) {
            closes += target to chosen
        }

        override fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt?): Boolean {
            sends += Triple(chosen, shown, reviewed)
            return true
        }

        override fun reopenPiChat(chosen: PaneSelection): Boolean {
            reopens += chosen
            return true
        }

        override fun discardDraftRecovery(chosen: PaneSelection) = error("Unexpected draft discard")
        override fun applyDraftRecovery(chosen: PaneSelection, basis: PiDraftBasis, phoneText: String) =
            error("Unexpected draft recovery")
        override fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt) = error("Unexpected tracking stop")
        override fun stopPiRun(chosen: PaneSelection, shown: PiStopRun) = error("Unexpected run stop")
        override fun editPiDraft(chosen: PaneSelection, before: String, text: String) = error("Unexpected draft edit")
        override fun newPiSession(chosen: PaneSelection, shown: PiDraftBasis) = error("Unexpected new session")
        override fun openPiModelPicker(chosen: PaneSelection) = error("Unexpected model picker open")
        override fun closePiModelPicker(chosen: PaneSelection) = error("Unexpected model picker close")
        override fun choosePiModelSetting(chosen: PaneSelection, revision: String, choice: PiModelChoice) =
            error("Unexpected model change")
    }
}
