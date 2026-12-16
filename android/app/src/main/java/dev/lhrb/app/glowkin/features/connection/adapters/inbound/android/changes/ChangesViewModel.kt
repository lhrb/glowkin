package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.changes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionPresentation
import dev.lhrb.app.glowkin.features.connection.domain.GitChangedFile
import dev.lhrb.app.glowkin.features.connection.domain.GitChangesFailure
import dev.lhrb.app.glowkin.features.connection.domain.GitChangesRequest
import dev.lhrb.app.glowkin.features.connection.domain.GitChangesSnapshot
import dev.lhrb.app.glowkin.features.connection.domain.PiGitChanges
import dev.lhrb.app.glowkin.features.connection.domain.PiWorkspaceTarget
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// Keep worktree operations under the retained connection adapter's shared route and network guards.
internal interface ChangesActions {
    val presentation: StateFlow<ConnectionPresentation>
    fun refreshGitChanges(target: PiWorkspaceTarget)
    fun selectGitPaths(target: PiWorkspaceTarget, shown: GitChangesSnapshot, paths: Set<String>)
    fun editGitMessage(target: PiWorkspaceTarget, message: String)
    fun commitGitChanges(target: PiWorkspaceTarget, shown: GitChangesSnapshot)
}

internal data class ChangesUiState(
    val selectionKey: Any? = null,
    val instanceId: String? = null,
    val target: PiWorkspaceTarget? = null,
    val snapshot: GitChangesSnapshot? = null,
    val checkedPaths: Set<String> = emptySet(),
    val message: String = "",
    val loading: Boolean = false,
    val status: String? = "Changes unavailable. Reconnect to the same Pi conversation.",
    val readError: String? = null,
    val commitOutcome: String? = null,
    val canRefresh: Boolean = false,
    val canEditMessage: Boolean = false,
    val canCommit: Boolean = false,
    val needsRead: Boolean = false,
) {
    val files: List<GitChangedFile> get() = snapshot?.files.orEmpty()
}

internal class ChangesViewModel(private val actions: ChangesActions) : ViewModel() {
    val uiState: StateFlow<ChangesUiState> = actions.presentation
        .map { it.toChangesUiState() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, actions.presentation.value.toChangesUiState())

    fun open(shown: ChangesUiState) = onLiveRoute(shown) { target, changes ->
        if (changes.needsRead()) actions.refreshGitChanges(target)
    }

    fun refresh(shown: ChangesUiState) = onLiveRoute(shown) { target, changes ->
        if (changes?.request == null) actions.refreshGitChanges(target)
    }

    fun selectPaths(shown: ChangesUiState, paths: Set<String>) = onLiveRoute(shown) { target, changes ->
        val snapshot = shown.snapshot ?: return@onLiveRoute
        if (changes?.snapshot === snapshot) actions.selectGitPaths(target, snapshot, paths)
    }

    fun editMessage(shown: ChangesUiState, message: String) = onLiveRoute(shown) { target, changes ->
        if (changes != null && changes.request == null) actions.editGitMessage(target, message)
    }

    fun commit(shown: ChangesUiState) = onLiveRoute(shown) { target, changes ->
        val snapshot = shown.snapshot ?: return@onLiveRoute
        if (shown.canCommit && changes?.commit(snapshot) != null) actions.commitGitChanges(target, snapshot)
    }

    private inline fun onLiveRoute(shown: ChangesUiState, action: (PiWorkspaceTarget, PiGitChanges?) -> Unit) {
        val target = shown.target ?: return
        val current = actions.presentation.value
        if (current.pane.selection?.uiKey === shown.selectionKey && current.pane.liveWorkspaceTarget(current.state) == target) {
            action(target, current.pane.changes?.takeIf { it.target == target })
        }
    }
}

private fun PiGitChanges?.needsRead(): Boolean = this == null ||
    (committed && snapshot == null && request == null && readFailure == null)

private fun ConnectionPresentation.toChangesUiState(): ChangesUiState {
    val chosen = pane.selection ?: return ChangesUiState()
    val target = pane.liveWorkspaceTarget(state)
    val changes = pane.changes
    val snapshot = changes?.snapshot?.takeIf { target != null }
    val request = changes?.request
    return ChangesUiState(
        selectionKey = chosen.uiKey,
        instanceId = pane.chat?.instanceId,
        target = target,
        snapshot = snapshot,
        checkedPaths = changes?.paths.orEmpty(),
        message = changes?.message.orEmpty(),
        loading = request != null,
        status = when {
            target == null -> "Changes unavailable. Reconnect to the same Pi conversation."
            request == GitChangesRequest.COMMIT -> "Creating commit…"
            request == GitChangesRequest.REFRESH -> "Reading changes…"
            changes == null -> "Ready to read changes."
            else -> null
        },
        readError = changes?.readFailure?.readNotice(),
        commitOutcome = changes?.commitFailure?.commitNotice() ?: "Commit created.".takeIf { changes?.committed == true },
        canRefresh = target != null && request == null,
        canEditMessage = target != null && request == null,
        canCommit = snapshot != null && changes.commit(snapshot) != null,
        needsRead = target != null && changes.needsRead(),
    )
}

private fun GitChangesFailure.readNotice(): String = when (this) {
    GitChangesFailure.UNSUPPORTED -> "Changes are disabled or unsupported by this PC bridge."
    GitChangesFailure.STALE -> "The Pi target changed. Refresh or reopen the chat."
    GitChangesFailure.REJECTED -> "This worktree or its changes aren’t supported. Review them on the PC."
    GitChangesFailure.TOO_LARGE -> "Too many changes to display. Review them on the PC."
    GitChangesFailure.UNAVAILABLE -> "Could not read changes. Refresh to try again."
}

private fun GitChangesFailure.commitNotice(): String = when (this) {
    GitChangesFailure.UNAVAILABLE -> "Commit outcome unknown. Check Git history on the PC before trying again."
    GitChangesFailure.UNSUPPORTED -> "Commit is disabled or unsupported. Refresh to review changes again."
    GitChangesFailure.STALE -> "Changes or the Pi target changed. Refresh and review before committing."
    GitChangesFailure.REJECTED -> "Git or the workspace rejected the commit. Refresh and review before committing."
    GitChangesFailure.TOO_LARGE -> "The commit request was too large. Refresh and review before committing."
}
