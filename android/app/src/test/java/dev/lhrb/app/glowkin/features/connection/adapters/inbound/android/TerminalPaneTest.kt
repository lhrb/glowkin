package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.*
import org.junit.Assert.*
import org.junit.Test

class TerminalPaneTest {
    private val endpoint = Endpoint.parse("localhost", 8080)
    private val session = SessionTarget("session", "generation")
    private val target = PaneTarget(session, "window", "pane")
    private val window = WorkspaceWindow("window", "shell", "pane", mode = WindowMode.TERMINAL)

    private fun state(window: WorkspaceWindow = this.window, input: Boolean = true) = ConnectionState(
        endpoint, ConnectionStatus.CONNECTED, Snapshot(
            "bridge", Workspace.Ready(session, "workspace", listOf(window)), terminalInputEnabled = input,
        ),
    )

    @Test fun onlyKnownTerminalsOpenRawButAForegroundProgramDoesNotInvalidateAnOpenTerminal() {
        val terminal = state()
        val unknown = state(window.copy(mode = WindowMode.UNKNOWN))
        val pi = state(window.copy(mode = WindowMode.PI))
        assertFalse(PaneSelection.forOpen(unknown, unknown, target)!!.terminal)
        assertFalse(PaneSelection.forOpen(pi, pi, target)!!.terminal)
        assertNull(PaneSelection.forOpen(terminal, unknown, target))
        assertNull(PaneSelection.forOpen(unknown, terminal, target))
        val open = PaneSelection.forOpen(terminal, terminal, target)!!
        assertTrue(open.terminal)
        assertTrue(open.allowsTerminalInput(unknown))
        assertFalse(open.allowsTerminalInput(pi))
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
        assertFalse(chosen.allowsTerminalInput(state(window.copy(id = "another"))))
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
        assertNull(terminalCommandError("π".repeat(128)))
        assertNotNull(terminalCommandError("π".repeat(129)))
        assertNull(terminalCommandError("  echo \"\$HOME\"  "))
        assertNotNull(terminalCommandError("one\ntwo"))
        assertNotNull(terminalCommandError("bad\u001bkey"))
    }
}
