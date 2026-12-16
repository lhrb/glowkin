package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.workspace.domain.*
import org.junit.Assert.*
import org.junit.Test

class PiCommandRouteTest {
    @Test fun commandsRequireTheConfirmedPiInstanceAndCurrentBridgeRoute() {
        val endpoint = Endpoint.parse("localhost", 8080)
        val session = SessionTarget("session", "generation")
        val target = PaneTarget(session, "window", "pane")
        val workspace = Workspace.Ready(session, "name", listOf(WorkspacePane("window", "name", "pane")))
        val state = WorkspaceState(endpoint, ConnectionStatus.CONNECTED, Snapshot("bridge", workspace))
        val chosen = PaneSelection(endpoint, target, "bridge")
        val chat = PiChatSnapshot("instance", "draft", "local PC draft", emptyList(), null, PiActivity.IDLE, false, true)
        assertFalse(chosen.confirmsCommandRoute(state, "instance"))
        chosen.route = PiPaneRoute.Chat(chat.instanceId, chat)
        assertTrue(chosen.confirmsCommandRoute(state, "instance"))
        assertFalse(chosen.confirmsCommandRoute(state, "another instance"))
        assertFalse(chosen.confirmsCommandRoute(state.copy(stale = true), "instance"))
        assertFalse(chosen.confirmsCommandRoute(state.copy(needsReconciliation = true), "instance"))
        assertFalse(chosen.confirmsCommandRoute(state.copy(endpoint = Endpoint.parse("other", 8080)), "instance"))
        assertFalse(chosen.confirmsCommandRoute(state.copy(snapshot = Snapshot("restarted", workspace)), "instance"))
        assertFalse(chosen.confirmsCommandRoute(state.copy(snapshot = Snapshot("bridge", workspace.copy(panes = emptyList()))), "instance"))
        chosen.route = PiPaneRoute.Chat(chat.instanceId, chat, pause = PiChatPause.UNAVAILABLE)
        assertFalse(chosen.confirmsCommandRoute(state, "instance"))
    }
}
