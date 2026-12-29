package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.PiWorkspaceTarget
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// Covers the bridge's five-second registration grace plus request latency.
internal const val SAVED_CHAT_POLL_INTERVAL_MS = 1_000L
internal const val SAVED_CHAT_POLL_WAIT_MS = 7_000L

internal data class ResumeChatUiState(
    val scope: ResumeScope,
    val query: String = "",
    // Null while loading or if the load failed. An empty list means no saved chats in this scope.
    val chats: List<SavedChat>? = null,
    val folder: String? = null,
    val loadFailure: SavedChatFailure? = null,
    val opening: SavedChat? = null,
    val openFailure: SavedChatFailure? = null,
    val recovery: ResumeRecovery? = null,
    val opened: PiWorkspaceTarget? = null,
) {
    val matches: List<SavedChat> get() {
        val term = query.trim()
        return chats.orEmpty().filter { chat ->
            chat.label.contains(term, ignoreCase = true) || chat.preview.contains(term, ignoreCase = true) ||
                chat.folder.contains(term, ignoreCase = true)
        }
    }
}

internal enum class ResumeRecovery { PENDING, UNCERTAIN, TARGET_UNAVAILABLE }

internal class ResumeChatViewModel(private val port: SavedChatPort) : ViewModel() {
    private val state = MutableStateFlow<ResumeChatUiState?>(null)
    val uiState = state.asStateFlow()
    private var request: SavedChatRequest? = null
    private var loadJob: Job? = null

    private data class Attempt(val operationId: String, val chat: SavedChat)
    // Keep unreconciled operations in memory if the user goes back. Reopening the same picker
    // must not turn a lost reply into another mutation.
    private val unresolved = mutableMapOf<SavedChatRequest, Attempt>()

    fun start(request: SavedChatRequest) {
        if (this.request != null) return
        this.request = request
        unresolved.keys.removeAll { it.bridge.endpoint == request.bridge.endpoint && it.bridge != request.bridge }
        val recovery = ResumeRecovery.UNCERTAIN.takeIf { request in unresolved }
        load(request, ResumeChatUiState(request.scope, recovery = recovery))
    }

    fun query(text: String) {
        val current = state.value ?: return
        state.value = current.copy(query = text)
    }

    fun retry() {
        val current = state.value ?: return
        val request = request ?: return
        if (current.opening == null && current.opened == null) load(request, current.copy(openFailure = null))
    }

    fun resume(chat: SavedChat, blocked: Boolean) {
        val current = state.value ?: return
        val request = request ?: return
        if (blocked || current.opening != null || request in unresolved || chat !in current.matches) return
        val attempt = Attempt(UUID.randomUUID().toString().replace("-", ""), chat)
        unresolved[request] = attempt
        runAttempt(request, attempt, checking = false)
    }

    fun checkAgain() {
        val current = state.value ?: return
        val request = request ?: return
        val attempt = unresolved[request] ?: return
        if (current.opening == null && current.opened == null) runAttempt(request, attempt, checking = true)
    }

    private fun runAttempt(request: SavedChatRequest, attempt: Attempt, checking: Boolean) {
        state.value = state.value?.copy(opening = attempt.chat, openFailure = null)
        viewModelScope.launch {
            val first = if (checking) port.checkSavedChat(request.bridge, attempt.operationId)
                else port.resumeSavedChat(request, attempt.chat.key, attempt.operationId)
            val result = if (first == SavedChatOutcome.Pending) pollOutcome(request.bridge, attempt.operationId) else first
            val fromCheck = checking || first == SavedChatOutcome.Pending
            val current = state.value ?: return@launch
            state.value = when (result) {
                is SavedChatOutcome.Verified -> current.copy(opening = null, recovery = null, opened = result.target)
                SavedChatOutcome.Pending -> current.copy(opening = null, recovery = ResumeRecovery.PENDING)
                SavedChatOutcome.Uncertain -> current.copy(opening = null, recovery = ResumeRecovery.UNCERTAIN)
                is SavedChatOutcome.Rejected -> {
                    // A read-only outcome check may fail without disproving the original launch.
                    val mayStillBeOpen = fromCheck && (result.failure == SavedChatFailure.UNSUPPORTED ||
                        result.failure == SavedChatFailure.UNAVAILABLE)
                    if (!mayStillBeOpen) unresolved.remove(request)
                    current.copy(opening = null, openFailure = result.failure,
                        recovery = ResumeRecovery.UNCERTAIN.takeIf { mayStillBeOpen })
                }
            }
        }
    }

    private suspend fun pollOutcome(bridge: SavedChatBridge, operationId: String): SavedChatOutcome {
        val outcome = withTimeoutOrNull(SAVED_CHAT_POLL_WAIT_MS) {
            var result: SavedChatOutcome = SavedChatOutcome.Pending
            while (result == SavedChatOutcome.Pending) {
                delay(SAVED_CHAT_POLL_INTERVAL_MS)
                result = port.checkSavedChat(bridge, operationId)
            }
            result
        }
        return outcome ?: SavedChatOutcome.Uncertain
    }

    fun opened(attach: (SavedChatRequest, PiWorkspaceTarget) -> Boolean) {
        val current = state.value ?: return
        val target = current.opened ?: return
        val request = request ?: return
        if (attach(request, target)) {
            unresolved.remove(request)
            leave()
        } else {
            state.value = current.copy(opened = null, recovery = ResumeRecovery.TARGET_UNAVAILABLE)
        }
    }

    fun leave(): Boolean {
        if (state.value?.opening != null) return false
        loadJob?.cancel()
        request = null
        state.value = null
        return true
    }

    private fun load(request: SavedChatRequest, current: ResumeChatUiState) {
        loadJob?.cancel()
        state.value = current.copy(chats = null, loadFailure = null)
        loadJob = viewModelScope.launch {
            val result = port.listSavedChats(request)
            val latest = state.value ?: return@launch
            state.value = when (result) {
                is SavedChatList.Available -> latest.copy(chats = result.chats.sortedByDescending { it.lastActivity }, folder = result.folder)
                is SavedChatList.Failed -> latest.copy(loadFailure = result.failure)
            }
        }
    }
}
