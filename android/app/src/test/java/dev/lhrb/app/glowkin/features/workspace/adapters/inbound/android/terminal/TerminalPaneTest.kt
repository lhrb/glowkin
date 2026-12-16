package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.domain.*
import org.junit.Assert.*
import org.junit.Test

class TerminalPaneTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val window = WorkspacePane("window", null, "pane", mode = PaneMode.TERMINAL, workingDirectory = "/home/user")

    private fun state(window: WorkspacePane = this.window, input: Boolean = true) = WorkspaceState(
        endpoint, ConnectionStatus.CONNECTED, Snapshot(
            "bridge", Workspace.Ready(session, "workspace", listOf(window)), terminalInputEnabled = input,
        ),
    )

    @Test fun onlyKnownTerminalsOpenRawButAForegroundProgramDoesNotInvalidateAnOpenTerminal() {
        val terminal = state()
        val unknown = state(window.copy(mode = PaneMode.UNKNOWN))
        val pi = state(window.copy(mode = PaneMode.PI))
        assertFalse(PaneSelection.forOpen(unknown, unknown, target)!!.terminal)
        assertFalse(PaneSelection.forOpen(pi, pi, target)!!.terminal)
        assertNull(PaneSelection.forOpen(terminal, unknown, target))
        assertNull(PaneSelection.forOpen(unknown, terminal, target))
        val open = PaneSelection.forOpen(terminal, terminal, target)!!
        assertTrue(open.terminal)
        assertTrue(open.allowsTerminalInput(unknown))
        assertFalse(open.allowsTerminalInput(pi))
    }

    @Test fun changingDirectoryKeepsTheSameUnnamedTerminalTarget() {
        val before = state()
        val moved = window.copy(workingDirectory = "/home/user/projects")
        val after = state(moved)
        val chosen = PaneSelection.forOpen(before, after, target)!!
        assertEquals(target, after.paneTarget(moved))
        assertTrue(chosen.terminal)
        assertTrue(chosen.allowsTerminalInput(after))
    }

    @Test fun terminalInputRequiresAnOptInAndAFreshExactTarget() {
        val current = state()
        val chosen = PaneSelection.forOpen(current, current, target)!!
        val snapshot = current.snapshot!!
        val workspace = snapshot.workspace as Workspace.Ready
        assertTrue(chosen.allowsTerminalInput(current))
        assertFalse(chosen.allowsTerminalInput(current.copy(snapshot = Snapshot(snapshot.revision, workspace))))
        assertFalse(chosen.allowsTerminalInput(current.copy(stale = true)))
        assertFalse(chosen.allowsTerminalInput(current.copy(needsReconciliation = true)))
        assertFalse(chosen.allowsTerminalInput(current.copy(endpoint = Endpoint.parse("other", 8080))))
        assertFalse(chosen.allowsTerminalInput(current.copy(snapshot = snapshot.copy(revision = "new"))))
        assertFalse(chosen.allowsTerminalInput(current.copy(snapshot = snapshot.copy(
            workspace = workspace.copy(target = session.copy(generation = "new")),
        ))))
        assertFalse(chosen.allowsTerminalInput(state(window.copy(paneId = "another"))))
        assertFalse(chosen.allowsTerminalInput(state(window.copy(windowId = "another"))))
    }

    @Test fun siblingsRouteIndependentlyAndBlockedPanesCannotOpenOrStayLive() {
        val shown = state()
        val snapshot = shown.snapshot!!
        val workspace = snapshot.workspace as Workspace.Ready
        val pi = window.copy(paneId = "other", mode = PaneMode.PI)
        val piTarget = target.copy(paneId = pi.paneId)
        val current = shown.copy(snapshot = snapshot.copy(workspace = workspace.copy(panes = listOf(pi, window))))
        val terminal = PaneSelection.forOpen(current, current, target)!!
        val chat = PaneSelection.forOpen(current, current, piTarget)!!
        assertTrue(terminal.terminal)
        assertFalse(chat.terminal)
        assertTrue(terminal.allowsTerminalInput(current))
        assertFalse(chat.allowsTerminalInput(current))
        assertEquals(piTarget, current.chatTarget(pi))
        assertNull(current.chatTarget(window))

        val blocked = window.copy(eligible = false)
        val updated = current.copy(snapshot = snapshot.copy(workspace = workspace.copy(panes = listOf(pi, blocked))))
        assertNull(updated.paneTarget(blocked))
        assertNull(PaneSelection.forOpen(current, updated, target))
        assertFalse(terminal.matches(updated))
        assertFalse(terminal.allowsTerminalInput(updated))
        assertTrue(chat.matches(updated))
    }

    @Test fun transientFailureKeepsOutputAndDraftUntilAFreshRead() {
        val live = TerminalPane(draft = "echo hi").afterRead(TerminalRead.Output("old"))
        val unavailable = live.afterRead(TerminalRead.Unavailable)
        assertEquals(TerminalStatus.UNAVAILABLE, unavailable.status)
        assertEquals("old", unavailable.output)
        assertEquals("echo hi", unavailable.draft)
        val restored = unavailable.afterRead(TerminalRead.Output("new"))
        assertEquals(TerminalStatus.LIVE, restored.status)
        assertEquals("new", restored.output)
    }

    @Test fun aPiMarkerFreezesRawOutputUntilLeavingTheRoute() {
        val waiting = TerminalPane(output = "old").afterRead(TerminalRead.PiDetected)
        assertEquals(TerminalStatus.WAITING_FOR_PI, waiting.status)
        assertEquals("old", waiting.output)
        assertSame(waiting, waiting.afterRead(TerminalRead.Unavailable))
        assertSame(waiting, waiting.afterRead(TerminalRead.Output("new")))
    }

    @Test fun uncertainCommandDoesNotLeaveTextReadyToSubmitAgain() {
        val pane = TerminalPane(draft = "echo hi")
        val rejected = pane.afterSend(ChangeOutcome.REJECTED, command = true)
        assertEquals("echo hi", rejected.draft)
        assertEquals(ChangeOutcome.REJECTED, rejected.sendOutcome)
        val uncertain = pane.afterSend(ChangeOutcome.UNCERTAIN, command = true)
        assertEquals("", uncertain.draft)
        assertEquals(ChangeOutcome.UNCERTAIN, uncertain.afterRead(TerminalRead.Output("new")).sendOutcome)
        assertEquals(pane.draft, pane.afterSend(ChangeOutcome.UNCERTAIN, command = false).draft)
    }

    @Test fun commandValidationCountsUtf8BytesAndRejectsMultilinePaste() {
        assertNull(validateTerminalCommand("π".repeat(128)))
        assertEquals(TerminalCommandError.TOO_LONG, validateTerminalCommand("π".repeat(129)))
        assertNull(validateTerminalCommand("  echo \"\$HOME\"  "))
        assertEquals(TerminalCommandError.NOT_SINGLE_LINE, validateTerminalCommand("one\ntwo"))
        assertEquals(TerminalCommandError.NOT_SINGLE_LINE, validateTerminalCommand("bad\u001bkey"))
    }
}
