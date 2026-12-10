package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.*
import org.junit.Assert.*
import org.junit.Test

class CloseWindowTargetTest {
    @Test fun chatCloseUsesTheOriginalVerifiedInstanceWithoutRequiringInventoryPiMode() {
        val endpoint = Endpoint.parse("localhost", 8080)
        val session = SessionTarget("session", "generation")
        val pane = PaneTarget(session, "window", "pane")
        val window = WorkspaceWindow("window", "name", "pane", mode = WindowMode.UNKNOWN)
        val workspace = Workspace.Ready(session, "name", listOf(window))
        val snapshot = Snapshot("bridge", workspace, closeWindowEnabled = true)
        val state = ConnectionState(endpoint, ConnectionStatus.CONNECTED, snapshot)
        val chat = PiChatSnapshot("original", "draft", null, emptyList(), null, PiActivity.IDLE, false, false)
        val route = PiPaneRoute.Chat(chat.instanceId, chat)
        val chosen = PaneSelection(endpoint, pane, "bridge", route)
        val preview = PanePreview(chosen, route)
        assertNull(state.closeWindowTarget(window))
        assertEquals(CloseWindowTarget(endpoint, pane, "bridge", "original"), preview.closeWindowTarget(state))
        assertNull(preview.closeWindowTarget(state.copy(snapshot = snapshot.copy(revision = "restarted"))))
        val absent = workspace.copy(windows = emptyList())
        assertNull(preview.closeWindowTarget(state.copy(snapshot = snapshot.copy(workspace = absent))))
        chosen.route = PiPaneRoute.Chat("original", pause = PiChatPause.UNAVAILABLE)
        assertNull(preview.closeWindowTarget(state))
        chosen.route = PiPaneRoute.Chat("replacement", chat.copy(instanceId = "replacement"))
        assertNull(preview.closeWindowTarget(state))
    }
}
