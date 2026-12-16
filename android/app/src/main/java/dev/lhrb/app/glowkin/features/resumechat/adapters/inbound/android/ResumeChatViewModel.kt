package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class ResumeScope(val title: String, val folder: String? = null) {
    ALL_PROJECTS("Resume saved chat"),
    CURRENT_FOLDER("Resume in this folder", "/home/demo/workspace/glowkin"),
}

internal data class SavedChat(
    val id: String,
    val name: String?,
    val preview: String,
    val folder: String,
    val lastActivity: Instant,
    val alreadyOpen: Boolean = false,
) {
    val label: String get() = name ?: preview
}

internal data class ResumeChatUiState(
    val scope: ResumeScope,
    val query: String = "",
    // Null while loading or if the load failed. An empty list means no saved chats in this scope.
    val chats: List<SavedChat>? = null,
    val loadFailed: Boolean = false,
    val opening: SavedChat? = null,
    val failedOpen: SavedChat? = null,
    val opened: SavedChat? = null,
) {
    val matches: List<SavedChat> get() {
        val term = query.trim()
        return chats.orEmpty().filter { chat ->
            chat.label.contains(term, ignoreCase = true) || chat.preview.contains(term, ignoreCase = true) ||
                chat.folder.contains(term, ignoreCase = true)
        }
    }
}

internal class ResumeChatViewModel(
    private val loadChats: suspend () -> List<SavedChat>?,
    private val resumeChat: suspend (SavedChat) -> Boolean,
) : ViewModel() {
    private val state = MutableStateFlow<ResumeChatUiState?>(null)
    val uiState = state.asStateFlow()
    private var request: Job? = null

    fun start(scope: ResumeScope) {
        if (state.value?.scope != scope) load(ResumeChatUiState(scope))
    }

    fun query(text: String) {
        val current = state.value ?: return
        state.value = current.copy(query = text)
    }

    fun retry() {
        val current = state.value ?: return
        if (current.loadFailed) load(current)
    }

    fun resume(chat: SavedChat, blocked: Boolean) {
        val current = state.value ?: return
        if (blocked || chat.alreadyOpen || current.opening != null || current.opened != null || chat !in current.matches) return
        state.value = current.copy(opening = chat, failedOpen = null)
        request = viewModelScope.launch {
            val success = resumeChat(chat)
            state.value = state.value?.copy(opening = null, opened = chat.takeIf { success }, failedOpen = chat.takeUnless { success })
        }
    }

    fun leave() {
        request?.cancel()
        state.value = null
    }

    private fun load(current: ResumeChatUiState) {
        request?.cancel()
        state.value = current.copy(chats = null, loadFailed = false)
        request = viewModelScope.launch {
            val chats = loadChats()
                ?.filter { current.scope.folder == null || it.folder == current.scope.folder }
                ?.sortedByDescending { it.lastActivity }
            state.value = state.value?.copy(chats = chats, loadFailed = chats == null)
        }
    }
}

// UI demo only. Never reads session files or calls the bridge.
internal object ResumeChatDemo {
    private val folder = checkNotNull(ResumeScope.CURRENT_FOLDER.folder)
    val chats = listOf(
        SavedChat("release", "Release checklist", "Review the Android release checklist before the next build.",
            folder, Instant.parse("2026-03-12T10:24:00Z")),
        SavedChat("search", null, "Make search results easier to scan on a small screen.",
            folder, Instant.parse("2026-03-11T16:08:00Z")),
        SavedChat("tests", "Garden layout tests", "Add tests for the spring planting calendar.",
            "/home/demo/workspace/garden-planner", Instant.parse("2026-03-11T09:52:00Z")),
        SavedChat("drafts", "Draft recovery", "Keep unsent text when the connection drops.",
            folder, Instant.parse("2026-03-10T14:15:00Z"), alreadyOpen = true),
        SavedChat("migration", "Migration notes", "Summarize the remaining data migration tasks.",
            "/home/demo/workspace/reading-list", Instant.parse("2026-03-09T12:05:00Z")),
    )

    suspend fun load(): List<SavedChat> {
        delay(300)
        return chats
    }

    suspend fun resume(chat: SavedChat): Boolean {
        delay(500)
        return chat.id != "search"
    }
}
