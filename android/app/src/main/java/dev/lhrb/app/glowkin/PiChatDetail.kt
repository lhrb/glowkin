package dev.lhrb.app.glowkin

import android.content.res.Configuration
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.SoftwareKeyboardControllerCompat
import dev.lhrb.app.glowkin.features.connection.PiSendNotice
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.Ink
import dev.lhrb.app.glowkin.ui.theme.Phosphor
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

internal data class PiChatMessage(val id: String, val role: PiChatRole, val text: String, val tool: String? = null)

internal enum class PiChatRole { USER, ASSISTANT, TOOL }

@Composable
internal fun PiChatDetail(
    messages: List<PiChatMessage>,
    subagents: List<String>?,
    draft: String?,
    canEdit: Boolean,
    notice: String?,
    queued: Boolean,
    onDraftChange: (String, String) -> Unit,
    modifier: Modifier,
    syncingDraft: Boolean = false,
    offersSend: Boolean = false,
    sending: Boolean = false,
    sendNotice: PiSendNotice? = null,
    sendFeedback: String? = null,
    onSend: (() -> Boolean)? = null,
    onStopTrackingSend: (() -> Unit)? = null,
    pendingDraft: Boolean = false,
    waitForDraftOnSend: () -> Boolean = { false },
    draftRecovery: String? = null,
    onDiscardDraftRecovery: () -> Unit = {},
    sendDraft: String? = draft,
) {
    val quietSync = pendingDraft && notice == null && draftRecovery == null
    var showSyncHint by remember(quietSync) { mutableStateOf(false) }
    LaunchedEffect(quietSync) {
        if (quietSync) {
            delay(500)
            showSyncHint = true
        }
    }
    var syncWaitTaps by remember(notice, draftRecovery, sendFeedback, sendNotice, sending) { mutableStateOf(0) }
    LaunchedEffect(syncWaitTaps) {
        if (syncWaitTaps > 0) {
            delay(3_000)
            syncWaitTaps = 0
        }
    }
    val runningSubagents = subagents.orEmpty()
    // A zero-height end marker lets even a tall final entry scroll fully into view.
    val endIndex = maxOf(messages.size, 1) + if (runningSubagents.isEmpty()) 0 else 1
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = endIndex)
    var followingLatest by rememberSaveable { mutableStateOf(true) }
    val historyScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                // Drag, fling and accessibility scroll dispatch deltas; remeasurement does not.
                val atBottom = !listState.canScrollForward
                if (consumed.y != 0f || (available.y < 0f && atBottom)) followingLatest = atBottom
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(messages, runningSubagents) {
        // Re-anchor on conversation or viewport changes, not on local tool expansion/collapse.
        snapshotFlow { listState.layoutInfo.viewportSize to followingLatest }.collectLatest { (_, following) ->
            if (following) {
                snapshotFlow { !listState.isScrollInProgress }.first { it }
                if (followingLatest) listState.requestScrollToItem(endIndex)
            }
        }
    }
    fun jumpToLatest() {
        followingLatest = true
        listState.requestScrollToItem(endIndex)
    }
    val sendAndFollow: (() -> Unit)? = onSend?.let { send ->
        { if (send()) jumpToLatest() }
    }
    val view = LocalView.current
    val waitingToSend = waitForDraftOnSend()
    val composerSend: (() -> Unit)? = if (!sending && (waitingToSend || onSend != null)) {
        {
            if (waitingToSend || waitForDraftOnSend()) {
                syncWaitTaps++
            } else {
                syncWaitTaps = 0
                if (onSend?.invoke() == true) {
                    SoftwareKeyboardControllerCompat(view).hide()
                    jumpToLatest()
                }
            }
        }
    } else null
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().nestedScroll(historyScroll),
                state = listState,
                contentPadding = PaddingValues(vertical = 16.dp),
            ) {
                if (messages.isEmpty()) {
                    item { Text("No messages to show.", style = MaterialTheme.typography.bodyMedium) }
                }
                itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                    Box(Modifier.padding(top = if (index == 0) 0.dp else 24.dp)) {
                        when (message.role) {
                            PiChatRole.USER -> PiUserBubble(message.text)
                            PiChatRole.ASSISTANT -> Text(message.text, style = MaterialTheme.typography.bodyLarge)
                            PiChatRole.TOOL -> PiToolResult(message) {
                                val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == message.id }
                                if (item != null && item.offset < 0) {
                                    // The old offset points into the body that is about to disappear.
                                    // Replace it with the preview in the same layout pass.
                                    listState.requestScrollToItem(item.index)
                                }
                            }
                        }
                    }
                }
                if (runningSubagents.isNotEmpty()) {
                    item {
                        Column(Modifier.padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("Running subagents", style = MaterialTheme.typography.titleSmall)
                            runningSubagents.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                }
                item { Spacer(Modifier.height(0.dp)) }
            }
            if (!followingLatest) {
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    TextButton(onClick = ::jumpToLatest) { Text("Jump to latest") }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Keep transient status above the composer so sync only resizes the conversation.
            when {
                notice != null -> Text(notice, style = MaterialTheme.typography.terminalMetadata)
                syncWaitTaps > 0 -> Text(
                    "Still syncing. Tap Send again when ready.",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.terminalMetadata,
                )
                showSyncHint -> Text("Syncing draft…", style = MaterialTheme.typography.terminalMetadata)
            }
            if (queued) {
                Text("Work queued on PC", style = MaterialTheme.typography.terminalMetadata)
            }
            if (draftRecovery != null) PiDraftRecovery(draftRecovery, onDiscardDraftRecovery)
            PiSendControls(sending, sendNotice, sendFeedback, sendDraft, sendAndFollow, onStopTrackingSend)
            if (draft == null) {
                Text("Draft unavailable. Send on PC.", style = MaterialTheme.typography.bodyMedium)
            } else {
                if (!offersSend && sendFeedback == null && sendNotice == null) {
                    Text(if (canEdit) "Send on PC" else "Read-only draft. Send on PC.", style = MaterialTheme.typography.bodySmall)
                }
                PiComposer(
                    draft = draft,
                    canEdit = canEdit,
                    syncing = syncingDraft || sending,
                    onDraftChange = onDraftChange,
                    showSend = (draft.isNotBlank() || onSend != null) && offersSend &&
                        (sendDraft != null || waitingToSend) && (sending || sendNotice !is PiSendNotice.Unconfirmed),
                    onSend = composerSend,
                )
            }
        }
    }
}

private val composerMenuShape = RoundedCornerShape(24.dp)

@Composable
private fun PiComposer(
    draft: String,
    canEdit: Boolean,
    syncing: Boolean,
    onDraftChange: (String, String) -> Unit,
    showSend: Boolean,
    onSend: (() -> Unit)?,
    initiallyFocused: Boolean = false,
) {
    var focused by remember { mutableStateOf(initiallyFocused) }
    var menuOpen by remember { mutableStateOf(false) }
    val expanded = focused || draft.isNotEmpty()
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (expanded) 24.dp else 28.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Box {
            PiDraftComposer(
                draft, canEdit, syncing, expanded, onDraftChange, { focused = it },
                Modifier.fillMaxWidth().then(
                    if (expanded) Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 48.dp)
                    else Modifier.padding(horizontal = 52.dp).heightIn(min = 48.dp),
                ),
            )
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(painterResource(R.drawable.ic_add), contentDescription = "More actions")
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        shape = composerMenuShape,
                        containerColor = colors.surfaceContainerHigh,
                    ) {
                        PiComposerExampleAction { menuOpen = false }
                    }
                }
                if (expanded) {
                    Text(
                        "Example model",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.terminalMetadata,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (showSend) {
                    IconButton(onClick = { onSend?.invoke() }, enabled = onSend != null) {
                        Box(
                            Modifier.size(36.dp).background(
                                if (onSend != null) Phosphor else colors.surfaceContainerHighest,
                                CircleShape,
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_send_up),
                                contentDescription = "Send",
                                tint = if (onSend != null) Ink else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PiComposerExampleAction(onClick: () -> Unit) {
    DropdownMenuItem(text = { Text("Example") }, onClick = onClick)
}

@Composable
internal fun PiDraftRecovery(text: String, onDiscard: () -> Unit) {
    Text("Phone draft not confirmed. Review the PC draft before applying it again.",
        style = MaterialTheme.typography.bodyMedium)
    SelectionContainer(Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState())) {
        Text(text.ifEmpty { "(Empty draft)" }, style = MaterialTheme.typography.bodyMedium)
    }
    TextButton(onClick = onDiscard) { Text("Dismiss phone draft") }
}

@Composable
internal fun PiSendControls(
    sending: Boolean,
    notice: PiSendNotice?,
    feedback: String?,
    draft: String?,
    onSend: (() -> Unit)?,
    onStopTracking: (() -> Unit)?,
) {
    val attempt = (notice as? PiSendNotice.Unconfirmed)?.attempt
    var reviewing by remember(attempt) { mutableStateOf(false) }
    val status = when {
        sending -> "Sending…"
        notice == PiSendNotice.HandedToPi -> "Handed to Pi. Checking chat…"
        notice == PiSendNotice.SeenInChat -> "Seen in chat"
        attempt != null -> "Send unconfirmed"
        else -> null
    }
    status?.let { Text(it, style = MaterialTheme.typography.terminalMetadata) }
    feedback?.let { Text(it, style = MaterialTheme.typography.terminalMetadata) }
    if (!sending && attempt != null) {
        Button(onClick = { reviewing = true }) { Text("Review and resend") }
        if (reviewing) {
            val matches = draft == attempt.text
            AlertDialog(
                onDismissRequest = { reviewing = false },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text("Review unconfirmed send") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("This prompt may already have reached Pi. Resending may run it twice. Check the conversation before resending.")
                        if (draft == null) {
                            Text("The current PC draft is unavailable. Wait for it before resending.")
                        } else if (!matches) {
                            Text("The current PC draft is different. To resend, review it and enter the attempted text in Draft first.")
                        } else if (onSend == null) {
                            Text("Resend is unavailable until the current draft is synced and Pi is idle.")
                        }
                        Text("Stop tracking only clears this notice. It cannot undo anything in Pi. Sending this prompt later may duplicate it.")
                        Text("Attempted text", style = MaterialTheme.typography.labelLarge)
                        Text(attempt.text)
                    }
                },
                confirmButton = {
                    if (matches) {
                        Button(onClick = {
                            reviewing = false
                            onSend?.invoke()
                        }, enabled = onSend != null) { Text("Resend draft") }
                    }
                },
                dismissButton = {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = {
                            reviewing = false
                            onStopTracking?.invoke()
                        }, enabled = onStopTracking != null) { Text("Stop tracking") }
                        TextButton(onClick = { reviewing = false }) { Text("Back to draft") }
                    }
                },
            )
        }
    }
}

@Composable
private fun PiUserBubble(text: String) {
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            modifier = Modifier.widthIn(max = maxWidth * 0.8f),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
        ) {
            Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
private fun PiToolResult(
    message: PiChatMessage,
    initiallyExpanded: Boolean = false,
    beforeCollapse: () -> Unit = {},
) {
    var expanded by remember(message.id) { mutableStateOf(initiallyExpanded) }
    val collapse = {
        beforeCollapse()
        expanded = false
    }
    val onLongPress by rememberUpdatedState(collapse)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        val collapseGesture = if (expanded) {
            Modifier.pointerInput(Unit) {
                detectTapGestures(onLongPress = { onLongPress() })
            }
        } else Modifier
        Column(
            collapseGesture.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(message.tool?.let { "Tool result: $it" } ?: "Tool result", style = MaterialTheme.typography.titleSmall)
            if (expanded) {
                PiChatMarkdown(message.text, Modifier.fillMaxWidth())
            } else {
                val preview = remember(message.text) { message.text.trim() }
                if (preview.isNotEmpty()) {
                    Text(
                        preview,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = PlexMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = { if (expanded) collapse() else expanded = true }) {
                Text(if (expanded) "Collapse" else "Expand")
            }
        }
    }
}

private val demoToolResult = PiChatMessage(
    "tool", PiChatRole.TOOL,
    """
        ### Export location
        The **daily summary** is generated by `make report`.

        ```kotlin
        fun export() {
            val path = "reports/daily/a-long-file-name-that-scrolls-within-this-block.txt"
            println(path)
        }
        ```
    """.trimIndent(),
    "Read file",
)

@Preview(name = "Conversation", widthDp = 400, heightDp = 720)
@Preview(name = "Narrow, large text, dark", widthDp = 320, heightDp = 640, fontScale = 1.4f,
    uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiChatDetailPreview() {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            PiChatDetail(
                messages = listOf(
                    PiChatMessage("user", PiChatRole.USER, "Where is the daily export?"),
                    PiChatMessage("assistant", PiChatRole.ASSISTANT,
                        "I’ll check the reporting configuration and see where it writes the daily summary."),
                    demoToolResult,
                ),
                subagents = listOf("Report configuration check"),
                draft = "Also check yesterday’s report.\nUse the local archive.",
                canEdit = true,
                notice = null,
                queued = true,
                onDraftChange = { _, _ -> },
                modifier = Modifier,
                offersSend = true,
                onSend = { true },
            )
        }
    }
}

@Preview(name = "Composer · idle", widthDp = 400)
@Composable
private fun PiIdleComposerPreview() = PiComposerPreview()

@Preview(name = "Composer · action menu", widthDp = 400)
@Composable
private fun PiComposerMenuPreview() = PiComposerPreview(menuOpen = true)

@Preview(name = "Composer · focused with model", widthDp = 400)
@Composable
private fun PiFocusedComposerPreview() = PiComposerPreview(focused = true)

@Preview(name = "Composer · expanded with Send", widthDp = 400)
@Composable
private fun PiExpandedComposerPreview() = PiComposerPreview(draft = "Please summarize the report.\n\nInclude the open questions.")

@Preview(name = "Composer · ten-line cap", widthDp = 400)
@Composable
private fun PiCappedComposerPreview() = PiComposerPreview(draft = (1..13).joinToString("\n") { "Draft line $it" })

@Composable
private fun PiComposerPreview(draft: String = "", focused: Boolean = false, menuOpen: Boolean = false) {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (menuOpen) {
                    Surface(shape = composerMenuShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shadowElevation = 6.dp) {
                        Box(Modifier.width(180.dp).padding(vertical = 8.dp)) {
                            PiComposerExampleAction {}
                        }
                    }
                }
                PiComposer(
                    draft = draft,
                    canEdit = true,
                    syncing = false,
                    onDraftChange = { _, _ -> },
                    showSend = draft.isNotBlank(),
                    onSend = {},
                    initiallyFocused = focused,
                )
            }
        }
    }
}

@Preview(name = "Expanded tool result", widthDp = 320)
@Composable
private fun PiExpandedToolPreview() {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            Box(Modifier.padding(16.dp)) {
                PiToolResult(demoToolResult, initiallyExpanded = true)
            }
        }
    }
}
