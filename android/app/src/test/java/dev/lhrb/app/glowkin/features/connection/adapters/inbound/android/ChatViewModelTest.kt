package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.PiChatMessage
import dev.lhrb.app.glowkin.PiChatRole
import dev.lhrb.app.glowkin.PiComposerCommands
import dev.lhrb.app.glowkin.features.connection.domain.*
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
    private val connection = ConnectionState(
        endpoint = endpoint,
        status = ConnectionStatus.CONNECTED,
        snapshot = Snapshot("bridge", Workspace.Ready(session, "Workspace", listOf(WorkspacePane("window", "Agent", "pane")))),
    )
    private val draft = PiSendDraft(PiDraftBasis("pi", "draft", "Review this change"), "send")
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

    private fun createViewModel() = ChatViewModel(actions).also { models += it }

    private fun publish(pane: PanePreview) {
        actions.presentation.value = ConnectionPresentation(state = connection, pane = pane, recovering = false)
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
        override val presentation = MutableStateFlow(ConnectionPresentation())
        val sends = mutableListOf<Triple<PaneSelection, PiSendDraft, PiSendAttempt?>>()
        val reopens = mutableListOf<PaneSelection>()

        override fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt?): Boolean {
            sends += Triple(chosen, shown, reviewed)
            return true
        }

        override fun reopenPiChat(chosen: PaneSelection): Boolean {
            reopens += chosen
            return true
        }

        override fun discardDraftRecovery(chosen: PaneSelection) = error("Unexpected draft discard")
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
