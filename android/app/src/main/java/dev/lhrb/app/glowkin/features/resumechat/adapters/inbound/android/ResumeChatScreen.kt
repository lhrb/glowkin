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
import dev.lhrb.app.glowkin.DestinationScaffold
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.PiChatDetail
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.PiChatMessage
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.PiChatRole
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
    onOpened: (SavedChat) -> Unit,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown?.takeIf { it.scope == scope } ?: ResumeChatUiState(scope)
    LaunchedEffect(scope) { viewModel.start(scope) }
    LaunchedEffect(state.opened) { state.opened?.let(onOpened) }
    ResumeChatScreen(state, blocker, onBack, viewModel::query, viewModel::retry) {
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
    onResume: (SavedChat) -> Unit = {},
) {
    Scaffold(topBar = { ResumeHeader(state.scope.title, onBack) }) { padding ->
        val focus = LocalFocusManager.current
        val matches = state.matches
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.scope.folder?.let {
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
                    if (blocker != null) ResumeNotice(blocker)
                    if (state.failedOpen != null && state.failedOpen !in matches) OpenFailureNotice()
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Recent chats · Sample data", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
                    when {
                        state.loadFailed -> {
                            ResumeNotice("Couldn’t load saved chats.", error = true)
                            TextButton(onClick = onRetry) { Text("Retry") }
                        }
                        state.chats == null -> ResumeProgress("Loading saved chats…")
                        state.chats.isEmpty() -> ResumeNotice("No saved chats.")
                        matches.isEmpty() -> ResumeNotice("No chats match your search.")
                    }
                }
            }
            items(matches, key = { it.id }) { chat ->
                val enabled = blocker == null && state.opening == null && state.opened == null && !chat.alreadyOpen
                ListItem(
                    headlineContent = { Text(chat.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ChatMetadata(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                                .withZone(ZoneId.systemDefault()).format(chat.lastActivity))
                            if (state.scope.folder == null) ChatMetadata(chat.folder)
                            if (chat.alreadyOpen) ChatMetadata("Already open")
                            if (state.opening == chat) ResumeProgress("Opening…")
                            if (state.failedOpen == chat) OpenFailureNotice()
                        }
                    },
                    modifier = Modifier.clickable(enabled = enabled, role = Role.Button, onClickLabel = "Resume chat") {
                        focus.clearFocus()
                        onResume(chat)
                    },
                )
            }
        }
    }
}

@Composable
private fun ResumeHeader(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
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

@Composable
private fun OpenFailureNotice() = ResumeNotice("Couldn’t open that chat. Try again or choose another.", error = true)

@Composable
private fun ResumeProgress(label: String) {
    ResumeNotice(label)
    LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
internal fun ResumedDemoChat(chat: SavedChat, onBack: () -> Unit) {
    DestinationScaffold(topBar = { ResumeHeader(chat.label, onBack) }) { modifier ->
        Column(modifier.padding(horizontal = 16.dp)) {
            ResumeNotice("Sample conversation · No live chat was switched.")
            PiChatDetail(
                messages = listOf(
                    PiChatMessage("first", PiChatRole.USER, chat.preview, null),
                    PiChatMessage("reply", PiChatRole.ASSISTANT, "This is a read-only sample transcript.", null),
                ),
                subagents = null,
                draft = null,
                canEdit = false,
                notice = null,
                queued = false,
                onDraftChange = { _, _ -> },
                modifier = Modifier.weight(1f),
            )
        }
    }
}
