package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.PiWorkspaceTarget
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun ResumeChatRoute(
    viewModel: ResumeChatViewModel,
    scope: ResumeScope,
    blocker: String?,
    onBack: () -> Unit,
    onOpened: (SavedChatRequest, PiWorkspaceTarget) -> Boolean,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown?.takeIf { it.scope == scope } ?: ResumeChatUiState(scope, chats = emptyList())
    if (shown == null) {
        Scaffold(topBar = { ResumeHeader("Resume saved chat", true, onBack) }) { padding ->
            Column(Modifier.padding(padding).padding(16.dp)) {
                ResumeNotice("This picker is no longer active. Go back and open saved chats again.")
            }
        }
        return
    }
    LaunchedEffect(state.opened) { viewModel.opened(onOpened) }
    ResumeChatScreen(state, blocker, onBack, viewModel::query, viewModel::retry, viewModel::checkAgain) {
        viewModel.resume(it, blocked = blocker != null)
    }
}

@Composable
internal fun ResumeChatScreen(
    state: ResumeChatUiState,
    blocker: String? = null,
    onBack: () -> Unit = {},
    onQuery: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    onCheckAgain: () -> Unit = {},
    onResume: (SavedChat) -> Unit = {},
) {
    val title = if (state.scope == ResumeScope.ALL_PROJECTS) "Resume saved chat" else "Resume in this folder"
    Scaffold(topBar = { ResumeHeader(title, state.opening == null, onBack) }) { padding ->
        val focus = LocalFocusManager.current
        val matches = state.matches
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.folder?.let {
                        Text(it, fontFamily = PlexMono, style = MaterialTheme.typography.bodyMedium)
                    }
                    OutlinedTextField(
                        value = state.query,
                        onValueChange = onQuery,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Search saved chats") },
                        singleLine = true,
                        readOnly = state.opening != null || state.opened != null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    )
                    if (blocker != null && state.opening == null && state.recovery == null) ResumeNotice(blocker)
                    state.openFailure?.let { failure ->
                        ResumeNotice(failure.message(state.scope), error = true)
                        if (state.recovery == null && (failure == SavedChatFailure.CONFLICT || failure == SavedChatFailure.GONE)) {
                            TextButton(onClick = onRetry) { Text("Refresh list") }
                        }
                    }
                    when {
                        state.opening != null -> ResumeProgress(if (state.recovery == null) "Opening…" else "Checking…")
                        state.recovery != null -> {
                            ResumeNotice(state.recovery.message, error = state.recovery != ResumeRecovery.PENDING)
                            TextButton(onClick = onCheckAgain) { Text("Check again") }
                        }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Recent chats", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    when {
                        state.loadFailure != null -> {
                            ResumeNotice(state.loadFailure.message(state.scope), error = true)
                            if (state.loadFailure == SavedChatFailure.UNAVAILABLE || state.loadFailure == SavedChatFailure.CONFLICT) {
                                TextButton(onClick = onRetry, enabled = state.opening == null) { Text("Retry list") }
                            }
                        }
                        state.chats == null -> ResumeProgress("Loading saved chats…")
                        state.chats.isEmpty() -> ResumeNotice("No saved chats.")
                        matches.isEmpty() -> ResumeNotice("No chats match your search.")
                    }
                }
            }
            items(matches, key = { it.key }) { chat ->
                val enabled = blocker == null && state.opening == null && state.opened == null && state.recovery == null
                ListItem(
                    headlineContent = { Text(chat.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ChatMetadata(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                                .withZone(ZoneId.systemDefault()).format(chat.lastActivity))
                            if (state.scope == ResumeScope.ALL_PROJECTS) ChatMetadata(chat.folder)
                            ChatMetadata(if (chat.alreadyOpen) "Open" else "Status unknown")
                        }
                    },
                    modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = if (chat.alreadyOpen) "Open chat" else "Resume chat") {
                        focus.clearFocus()
                        onResume(chat)
                    },
                )
            }
        }
    }
}

@Composable
private fun ResumeHeader(title: String, canGoBack: Boolean, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack, enabled = canGoBack) {
            Icon(painterResource(R.drawable.ic_back), contentDescription = "Back")
        }
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun ChatMetadata(text: String) {
    Text(text, fontFamily = PlexMono, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ResumeNotice(text: String, error: Boolean = false) {
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun SavedChatFailure.message(scope: ResumeScope): String = when (this) {
    SavedChatFailure.INVALID -> "The bridge rejected this request. Update the app and PC bridge."
    SavedChatFailure.DISABLED -> if (scope == ResumeScope.CURRENT_FOLDER) {
        "Enable saved chat resume and pane input on the PC bridge."
    } else "Start the PC bridge with --enable-saved-chat."
    SavedChatFailure.UNSUPPORTED -> "Saved chats are unavailable on this bridge. Check the bridge version on the PC."
    SavedChatFailure.CONFLICT -> "The workspace changed or Pi is busy. Go back and check the workspace."
    SavedChatFailure.GONE -> if (scope == ResumeScope.CURRENT_FOLDER) {
        "This folder or chat is no longer available. Go back and check it on the PC."
    } else "This chat is no longer available. Refresh the list or choose another."
    SavedChatFailure.UNAVAILABLE -> "Couldn’t reach saved chats. Check the PC bridge and try again."
    SavedChatFailure.BLOCKED -> "Go back and check that Pi is idle and the draft is clear before switching chats."
}

private val ResumeRecovery.message: String get() = when (this) {
    ResumeRecovery.PENDING -> "Pi hasn’t finished opening the chat. Check again in a moment."
    ResumeRecovery.UNCERTAIN -> "Couldn’t confirm the chat opened. Check again without sending another request to open it."
    ResumeRecovery.TARGET_UNAVAILABLE -> "Pi reported the chat open, but it can’t be attached yet. Check the workspace and your current draft, then check again."
}

@Composable
private fun ResumeProgress(label: String) {
    ResumeNotice(label)
    LinearProgressIndicator(Modifier.fillMaxWidth())
}
