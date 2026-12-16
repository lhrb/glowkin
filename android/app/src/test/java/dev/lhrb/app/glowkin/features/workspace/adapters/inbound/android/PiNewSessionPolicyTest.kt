package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.PiComposerCommands
import dev.lhrb.app.glowkin.features.workspace.domain.*
import org.junit.Assert.*
import org.junit.Test

class PiNewSessionPolicyTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val window = WorkspacePane("window", "name", "pane")
    private val workspace = Workspace.Ready(session, "name", listOf(window))
    private val state = WorkspaceState(endpoint, ConnectionStatus.CONNECTED, Snapshot("bridge", workspace))
    private val chat = PiChatSnapshot("pi", "draft", "", emptyList(), null, PiActivity.IDLE, false, true)
    private val route = PiPaneRoute.Chat(chat.instanceId, chat)
    private val selection = PaneSelection(endpoint, target, "bridge", route)
    private val frame = PiDraftFrame("pi", "draft", "", editable = true, sendable = false)
    private val draft = PiDraftView(DraftLink.LIVE, frame, pending = null, recovery = null)
    private val basis = PiDraftBasis("pi", "draft", "")
    private val pane = PanePreview(selection, route, draft)

    @Test fun requiresTheCurrentIdleInstanceAndExactlyEmptySyncedEditor() {
        assertEquals(basis, pane.newSessionDraft(state, busy = false))
        for (blocked in listOf(
            draft.copy(link = DraftLink.DISCONNECTED), draft.copy(frame = null),
            draft.copy(frame = frame.copy(text = " ")), draft.copy(frame = frame.copy(text = null)),
            draft.copy(frame = frame.copy(editable = false)), draft.copy(frame = frame.copy(instanceId = "other")),
            draft.copy(frame = frame.copy(revision = "new")), draft.copy(pending = ""), draft.copy(recovery = ""),
        )) assertNull(pane.copy(draft = blocked).newSessionDraft(state, busy = false))

        for (blocked in listOf(
            route.copy(snapshot = chat.copy(inputEnabled = false)), route.copy(snapshot = chat.copy(draft = "\t")),
            route.copy(snapshot = chat.copy(draft = null)), route.copy(snapshot = chat.copy(queued = true)),
            route.copy(snapshot = chat.copy(activity = PiActivity.WORKING)), route.copy(instanceId = "other"),
            route.copy(pause = PiChatPause.UNAVAILABLE), PiPaneRoute.Exited,
        )) {
            selection.route = blocked
            // The worker must reject a stale UI even if it still shows the old live snapshot.
            assertNull(pane.newSessionDraft(state, busy = false))
        }
    }

    @Test fun rejectsStaleRouteAndUnresolvedLocalWork() {
        for (blocked in listOf(
            state.copy(stale = true), state.copy(needsReconciliation = true),
            state.copy(snapshot = Snapshot("restarted", workspace)),
            state.copy(snapshot = Snapshot("bridge", workspace.copy(panes = emptyList()))),
        )) assertNull(pane.newSessionDraft(blocked, busy = false))

        assertNull(pane.newSessionDraft(state, busy = true))
        val commands = PiComposerCommands({ _, _ -> }, { false })
        commands.browse()
        assertNull(pane.copy(commands = commands).newSessionDraft(state, busy = false))
        commands.closePicker()
        commands.restoreUncertainty()
        assertNull(pane.copy(commands = commands).newSessionDraft(state, busy = false))
        val send = PiSendAttempt(PiSendDraft(basis.copy(text = "prior prompt"), "send"), null)
        for (blocked in listOf(
            pane.copy(sending = true), pane.copy(sendNotice = PiSendNotice.HandedToPi),
            pane.copy(sendNotice = PiSendNotice.Unconfirmed(send)), pane.copy(requestingSession = true),
            pane.copy(newSessionOutcome = PiNewSessionOutcome.ACCEPTED),
            pane.copy(newSessionOutcome = PiNewSessionOutcome.UNCERTAIN),
        )) assertNull(blocked.newSessionDraft(state, busy = false))
    }

    @Test fun historySharesEmptyIdleDraftPolicyAndRejectsOtherInFlightActions() {
        assertEquals(basis, pane.historyDraft(state, busy = false))
        assertNull(pane.historyDraft(state, busy = true))
        assertNull(pane.copy(draft = draft.copy(pending = "")).historyDraft(state, busy = false))
        assertNull(pane.copy(draft = draft.copy(frame = frame.copy(text = " "))).historyDraft(state, busy = false))
        assertNull(pane.copy(sending = true).historyDraft(state, busy = false))
        assertNull(pane.copy(requestingSession = true).historyDraft(state, busy = false))
        assertNull(pane.copy(stop = PiStopView(pending = true)).historyDraft(state, busy = false))
        val commands = PiComposerCommands({ _, _ -> }, { false })
        commands.browse()
        assertNull(pane.copy(commands = commands).historyDraft(state, busy = false))
        val worktree = PiGitChanges(PiWorkspaceTarget(endpoint, target, "bridge", chat.instanceId)).committing()
        assertNull(pane.copy(changes = worktree).historyDraft(state, busy = false))
        selection.route = route.copy(instanceId = "other")
        assertNull(pane.historyDraft(state, busy = false))
    }

    @Test fun explicitReopenUsesCurrentRevisionOfSameEligibleTargetAndNoOldStateOrUnreadAck() {
        val current = state.copy(snapshot = Snapshot("new-bridge", workspace))
        assertNull(selection.freshChatForReopen(current))
        selection.sessionChange.outcome = PiNewSessionOutcome.BLOCKED
        assertNull(selection.freshChatForReopen(current))

        for (outcome in listOf(PiNewSessionOutcome.ACCEPTED, PiNewSessionOutcome.UNCERTAIN)) {
            selection.sessionChange.outcome = outcome
            selection.sync.discardRecovery()
            val source = selection.sync.open(chat.instanceId)!!
            selection.sync.receive(source, frame)
            selection.sync.edit("", "old local draft")
            selection.sync.disconnect()
            assertEquals("old local draft", selection.sync.view.recovery)
            selection.route = PiPaneRoute.Exited
            val unavailable = current.copy(snapshot = null)
            val replacementPane = current.copy(snapshot = Snapshot("new-bridge", workspace.copy(panes = listOf(window.copy(paneId = "other")))))
            val replacementSession = current.copy(snapshot = Snapshot("new-bridge", workspace.copy(target = session.copy(generation = "other"))))
            assertNull(selection.freshChatForReopen(unavailable))
            assertNull(selection.freshChatForReopen(replacementPane))
            assertNull(selection.freshChatForReopen(replacementSession))
            assertNull(selection.freshChatForReopen(current.copy(endpoint = Endpoint.parse("other", 8080))))
            assertEquals(outcome, selection.sessionChange.outcome)

            val fresh = selection.freshChatForReopen(current)!!
            assertEquals(target, fresh.target)
            assertEquals("new-bridge", fresh.revision)
            assertEquals(PiPaneRoute.Chat(), fresh.route)
            assertEquals(PiDraftView(DraftLink.CONNECTING, null, null, null), fresh.sync.view)
            assertEquals(outcome, fresh.sessionChange.outcome)
            assertFalse(fresh.opening)
            assertNull(fresh.chatReadRoute(explicitReopen = false))
            val explicitRead = fresh.chatReadRoute(explicitReopen = true)!!
            assertNull(explicitRead.instanceId)
            fresh.route = explicitRead.afterRead(PiChatRead.Unsupported)
            assertNull(fresh.chatReadRoute(explicitReopen = false))
            assertEquals(outcome, fresh.sessionChange.outcome)
            val retry = fresh.freshChatForReopen(current)!!
            val retryRoute = retry.chatReadRoute(explicitReopen = true)!!
            // Reopen may find the same instance. Subsequent polling stays bound to it.
            retry.route = retryRoute.afterRead(PiChatRead.Available(chat))
            assertEquals(chat.instanceId, retry.chatReadRoute(explicitReopen = false)?.instanceId)
        }
    }
}
