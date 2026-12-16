package dev.lhrb.app.glowkin.features.resumechat.domain

import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.PaneMode
import dev.lhrb.app.glowkin.features.workspace.domain.PiWorkspaceTarget
import dev.lhrb.app.glowkin.features.workspace.domain.WorkspaceState
import java.time.Instant

internal enum class ResumeScope { ALL_PROJECTS, CURRENT_FOLDER }

internal data class SavedChatBridge(val endpoint: Endpoint, val revision: String) {
    companion object {
        fun from(state: WorkspaceState): SavedChatBridge? {
            val snapshot = state.snapshot ?: return null
            val endpoint = state.endpoint ?: return null
            return SavedChatBridge(endpoint, snapshot.revision).takeIf {
                snapshot.resumeSavedChat && state.status == ConnectionStatus.CONNECTED &&
                    !state.stale && !state.needsReconciliation
            }
        }
    }

    fun canAttach(target: PiWorkspaceTarget, state: WorkspaceState): Boolean =
        from(state) == this && target.endpoint == endpoint && target.bridgeRevision == revision &&
            state.readablePane(target.pane)?.let {
                // The close-pane capability controls whether inventory includes the Pi instance ID.
                // The subsequent chat read always uses the exact verified instance.
                it.mode != PaneMode.TERMINAL && (it.piInstanceId == null || it.piInstanceId == target.instanceId)
            } == true
}

internal data class SavedChatRequest(val bridge: SavedChatBridge, val source: PiWorkspaceTarget? = null) {
    val scope get() = if (source == null) ResumeScope.ALL_PROJECTS else ResumeScope.CURRENT_FOLDER
}

internal data class SavedChat(
    val key: String,
    val name: String?,
    val preview: String,
    val folder: String,
    val lastActivity: Instant,
    val alreadyOpen: Boolean = false,
) {
    val label: String get() = name?.takeIf(String::isNotBlank) ?: preview.ifBlank { "Untitled chat" }
}

internal enum class SavedChatFailure { INVALID, DISABLED, UNSUPPORTED, CONFLICT, GONE, UNAVAILABLE, BLOCKED }

internal sealed interface SavedChatList {
    data class Available(val chats: List<SavedChat>, val folder: String?) : SavedChatList
    data class Failed(val failure: SavedChatFailure) : SavedChatList
}

internal sealed interface SavedChatOutcome {
    data class Verified(val target: PiWorkspaceTarget) : SavedChatOutcome
    data object Pending : SavedChatOutcome
    data object Uncertain : SavedChatOutcome
    data class Rejected(val failure: SavedChatFailure) : SavedChatOutcome
}

internal interface SavedChatPort {
    suspend fun listSavedChats(request: SavedChatRequest): SavedChatList
    suspend fun resumeSavedChat(request: SavedChatRequest, key: String, operationId: String): SavedChatOutcome
    suspend fun checkSavedChat(bridge: SavedChatBridge, operationId: String): SavedChatOutcome
}
