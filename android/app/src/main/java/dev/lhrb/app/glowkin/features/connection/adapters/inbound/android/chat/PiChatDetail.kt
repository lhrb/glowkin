package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.view.SoftwareKeyboardControllerCompat
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiStopView
import dev.lhrb.app.glowkin.features.connection.domain.PiActivity
import dev.lhrb.app.glowkin.features.connection.domain.PiAssistantOutcome
import dev.lhrb.app.glowkin.features.connection.domain.PiChatWork
import dev.lhrb.app.glowkin.features.connection.domain.PiDraftBasis
import dev.lhrb.app.glowkin.features.connection.domain.PiCommandComposer
import dev.lhrb.app.glowkin.features.connection.domain.PiCurrentTool
import dev.lhrb.app.glowkin.features.connection.domain.PiNewSessionOutcome
import dev.lhrb.app.glowkin.features.connection.domain.PiStopOutcome
import dev.lhrb.app.glowkin.features.connection.domain.PiStopRun
import dev.lhrb.app.glowkin.features.connection.domain.PiSubagent
import dev.lhrb.app.glowkin.features.connection.domain.PiSubagentState
import dev.lhrb.app.glowkin.features.connection.domain.PiSubagentStopReason
import dev.lhrb.app.glowkin.features.connection.domain.PiToolRun
import dev.lhrb.app.glowkin.features.connection.domain.PiToolState
import dev.lhrb.app.glowkin.features.connection.domain.isValidPiDraft
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.Ink
import dev.lhrb.app.glowkin.ui.theme.Phosphor
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

internal data class PiChatMessage(
    val id: String,
    val role: PiChatRole,
    val text: String,
    val tool: String? = null,
    val toolState: PiToolState? = null,
    val outcome: PiAssistantOutcome? = null,
)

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
    activity: PiActivity? = null,
    work: PiChatWork? = null,
    model: String? = null,
    modelPicker: (@Composable () -> Unit)? = null,
    toolRuns: List<PiToolRun> = emptyList(),
    commandState: PiCommandComposer.View? = null,
    commandActions: PiCommandCallbacks? = null,
    commandSendReady: Boolean = true,
    showNewSession: Boolean = false,
    onNewSession: (() -> Boolean)? = null,
    onResumeInFolder: (() -> Unit)? = null,
    sessionActionsLocked: Boolean = false,
    sessionFeedback: @Composable () -> Unit = {},
    stop: PiStopView = PiStopView(),
    onStop: (() -> Unit)? = null,
    draftOffline: Boolean = false,
    recoveryBasis: PiDraftBasis? = null,
    onApplyRecovery: (PiDraftBasis, String) -> Unit = { _, _ -> },
    currentDraftText: (() -> String?)? = null,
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
    val runningSubagents = if (work?.subagents == null) subagents.orEmpty() else emptyList()
    // A zero-height end marker lets even a tall final entry scroll fully into view.
    val endIndex = maxOf(messages.size + toolRuns.size, 1) + if (runningSubagents.isEmpty()) 0 else 1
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
    LaunchedEffect(messages, toolRuns, runningSubagents) {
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
                if (messages.isEmpty() && toolRuns.isEmpty()) {
                    item { Text("No messages to show.", style = MaterialTheme.typography.bodyMedium) }
                }
                itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                    Box(Modifier.padding(top = if (index == 0) 0.dp else 24.dp)) {
                        when (message.role) {
                            PiChatRole.USER -> PiUserBubble(message.text)
                            PiChatRole.ASSISTANT -> PiAssistantReply(message.text, message.outcome)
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
                itemsIndexed(toolRuns, key = { _, run -> run.id }) { index, run ->
                    Box(Modifier.padding(top = if (messages.isEmpty() && index == 0) 0.dp else 24.dp)) {
                        PiToolRunCard(run)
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
            if (activity == PiActivity.WORKING) PiWorkingIndicator(work?.tool, stop.run != null, onStop)
            work?.subagents?.takeIf { it.isNotEmpty() }?.let { PiSubagentActivity(it) }
            PiStopFeedback(stop)
            if (queued) {
                Text("Work queued on PC", style = MaterialTheme.typography.terminalMetadata)
            }
            sessionFeedback()
            if (!sessionActionsLocked && draftRecovery != null) {
                PiDraftReview(draftRecovery, recoveryBasis, onDiscardDraftRecovery, onApplyRecovery)
            }
            if (!sessionActionsLocked) PiSendControls(sending, sendNotice, sendFeedback, sendDraft, sendAndFollow, onStopTrackingSend)
            if (!sessionActionsLocked && draft == null) Text("Draft unavailable. Send on PC.", style = MaterialTheme.typography.bodyMedium)
            if (!sessionActionsLocked && (draft != null || commandState != null)) {
                val phoneOnly = draftOffline || draftRecovery != null
                if (!phoneOnly && !offersSend && sendFeedback == null && sendNotice == null) {
                    Text(if (canEdit) "Send on PC" else "Read-only draft. Send on PC.", style = MaterialTheme.typography.bodySmall)
                }
                PiComposer(
                    draft = draft.orEmpty(),
                    canEdit = canEdit && draft != null,
                    syncing = syncingDraft || sending,
                    onDraftChange = onDraftChange,
                    showSend = if (phoneOnly) !draft.isNullOrBlank() else
                        (!draft.isNullOrBlank() || onSend != null) && offersSend &&
                            (sendDraft != null || waitingToSend) && (sending || sendNotice !is PiSendNotice.Unconfirmed),
                    onSend = composerSend.takeUnless { phoneOnly },
                    currentDraftText = currentDraftText,
                    modelLabel = model,
                    modelPicker = modelPicker,
                    commandState = commandState,
                    commandActions = commandActions,
                    commandSendReady = commandSendReady,
                    showNewSession = showNewSession,
                    onNewSession = onNewSession?.let { start ->
                        { if (start()) SoftwareKeyboardControllerCompat(view).hide() }
                    },
                    onResumeInFolder = onResumeInFolder,
                    onCommandStarted = {
                        SoftwareKeyboardControllerCompat(view).hide()
                        jumpToLatest()
                    },
                )
            }
        }
    }
}

private val composerMenuShape = RoundedCornerShape(24.dp)

@Composable
internal fun PiComposer(
    draft: String,
    canEdit: Boolean,
    syncing: Boolean,
    onDraftChange: (String, String) -> Unit,
    showSend: Boolean,
    onSend: (() -> Unit)?,
    initiallyFocused: Boolean = false,
    modelLabel: String? = null,
    modelPicker: (@Composable () -> Unit)? = null,
    commandState: PiCommandComposer.View? = null,
    commandActions: PiCommandCallbacks? = null,
    commandSendReady: Boolean = true,
    onCommandStarted: () -> Unit = {},
    showNewSession: Boolean = false,
    onNewSession: (() -> Unit)? = null,
    onResumeInFolder: (() -> Unit)? = null,
    currentDraftText: (() -> String?)? = null,
) {
    var focused by remember { mutableStateOf(initiallyFocused) }
    var menuOpen by remember { mutableStateOf(false) }
    var focusRequest by remember { mutableIntStateOf(0) }
    val localInput = commandState?.blocksChatSend == true
    val input = commandState?.editorText(draft) ?: draft
    val prompt = commandState?.command
    val expanded = focused || input.isNotEmpty() || prompt != null
    val colors = MaterialTheme.colorScheme
    val send: (() -> Unit)? = when {
        commandState?.canRun == true && commandSendReady && commandActions != null -> {
            { if (commandActions.send()) onCommandStarted() }
        }
        !localInput -> onSend?.let { sendChat ->
            // A native edit can enter command mode before the next Compose frame.
            { if (commandActions?.blocksChatSendNow?.invoke() != true) sendChat() }
        }
        else -> null
    }
    Column {
        if (commandState != null && commandActions != null) {
            PiCommandFeedback(commandState, commandActions.reviewedChat)
            if (commandState.pickerOpen) {
                PiCommandPicker(
                    state = commandState,
                    onSelect = { if (commandActions.select(it)) focusRequest++ },
                    onClose = commandActions.closePicker,
                    onRefresh = commandActions.refresh,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        val actions: @Composable (Modifier) -> Unit = { modifier ->
            Row(
                modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    val commandRunning = commandState?.running == true
                    IconButton(onClick = { menuOpen = true }, enabled = !commandRunning || onResumeInFolder != null) {
                        Icon(painterResource(R.drawable.ic_add), contentDescription = "More actions")
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        shape = composerMenuShape,
                        containerColor = colors.surfaceContainerHigh,
                    ) {
                        if (commandActions != null) {
                            DropdownMenuItem(text = { Text("Commands") }, enabled = !commandRunning, onClick = {
                                menuOpen = false
                                commandActions.browse()
                                focusRequest++
                            })
                        } else if (!showNewSession && onResumeInFolder == null) {
                            PiComposerExampleAction { menuOpen = false }
                        }
                        if (showNewSession) {
                            DropdownMenuItem(
                                text = { Text("New session") },
                                enabled = onNewSession != null && !commandRunning,
                                onClick = {
                                    menuOpen = false
                                    onNewSession?.invoke()
                                },
                            )
                        }
                        if (onResumeInFolder != null) {
                            DropdownMenuItem(text = { Text("Resume in this folder") }, onClick = {
                                menuOpen = false
                                onResumeInFolder()
                            })
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    if (modelPicker != null) {
                        modelPicker()
                    } else if (expanded && modelLabel != null) {
                        Text(modelLabel, style = MaterialTheme.typography.terminalMetadata,
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if ((showSend && !localInput) || prompt != null) {
                    IconButton(onClick = { send?.invoke() }, enabled = send != null) {
                        Box(
                            Modifier.size(36.dp).background(
                                if (send != null) Phosphor else colors.surfaceContainerHighest,
                                CircleShape,
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painterResource(R.drawable.ic_send_up),
                                contentDescription = if (prompt != null) "Send command" else "Send",
                                tint = if (send != null) Ink else colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(if (expanded) 24.dp else 28.dp),
            color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column {
                Box {
                    Column {
                        if (prompt != null) {
                            InputChip(
                                selected = true,
                                onClick = {
                                    commandActions?.removeCommand?.invoke()
                                    focusRequest++
                                },
                                label = { Text(prompt.invocation) },
                                trailingIcon = { Text("×", Modifier.clearAndSetSemantics {}) },
                                modifier = Modifier.padding(start = 16.dp).semantics {
                                    onClick(label = "Remove ${prompt.invocation}", action = null)
                                },
                                enabled = commandState?.running != true,
                            )
                        } else if (commandState?.detachedArguments == true) {
                            Text(
                                "Choose a command to use these arguments, or clear them to return to the draft.",
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        val commandNotice = when {
                            prompt == null || commandState?.pickerOpen == true || commandState?.running == true -> null
                            !isValidPiDraft(input) -> "Arguments must be valid draft text and at most 16 KiB."
                            commandState?.needsSelection == true && commandState.outcome == null -> "Open Commands to select again."
                            commandState?.canRun == true && !commandSendReady -> "Command Send is available when this Pi chat is live and idle."
                            else -> null
                        }
                        if (commandNotice != null) Text(commandNotice, Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.bodySmall)
                        PiDraftComposer(
                            input, if (localInput) commandState?.running != true else canEdit,
                            if (localInput) commandState?.running == true else syncing, expanded,
                            { before, text ->
                                // An old native editor callback must never promote local arguments to the PC draft.
                                if (commandActions?.edit?.invoke(before, text, localInput) != true && !localInput) {
                                    onDraftChange(before, text)
                                }
                            },
                            { focused = it },
                            Modifier.fillMaxWidth().then(
                                when {
                                    modelPicker != null -> Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)
                                    expanded -> Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 48.dp)
                                    else -> Modifier.padding(horizontal = 52.dp).heightIn(min = 48.dp)
                                },
                            ),
                            focusRequest = focusRequest,
                            argumentInput = prompt != null || commandState?.detachedArguments == true,
                            commandSearch = commandState?.pickerOpen == true && prompt == null && commandState.detachedArguments.not(),
                            currentDraftText = if (localInput) null else currentDraftText,
                        )
                    }
                    if (modelPicker == null) actions(Modifier.align(Alignment.BottomCenter))
                }
                if (modelPicker != null) actions(Modifier)
            }
        }
    }
}

@Composable
private fun PiComposerExampleAction(onClick: () -> Unit) {
    DropdownMenuItem(text = { Text("Example") }, onClick = onClick)
}

@Composable
internal fun PiNewSessionFeedback(
    requesting: Boolean,
    outcome: PiNewSessionOutcome?,
    reopening: Boolean,
    reopenFailed: Boolean,
    canReopen: Boolean,
    onReopen: () -> Unit,
) {
    val message = if (requesting) "Requesting a new session…" else when (outcome) {
        PiNewSessionOutcome.ACCEPTED -> "Pi accepted the request. It may still be switching or may cancel it. Reopen to read the current chat."
        PiNewSessionOutcome.UNCERTAIN -> "Could not confirm whether Pi accepted the request. Reopen to read the current chat."
        PiNewSessionOutcome.BLOCKED -> "New session not started. The bridge or Pi may be busy, the draft may not be empty, or the chat changed."
        PiNewSessionOutcome.DISABLED -> "New session is disabled on the PC bridge."
        PiNewSessionOutcome.UNSUPPORTED -> "New session is unsupported. Update the PC bridge and Pi extension."
        PiNewSessionOutcome.EXITED -> "New session not started. This Pi instance exited."
        PiNewSessionOutcome.INVALID -> "The bridge rejected the New session request."
        null -> return
    }
    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
    if (outcome?.requiresReopen == true) {
        val status = when {
            reopening -> "Reading the current chat…"
            !canReopen -> "You can reopen the chat when the agent is reachable."
            reopenFailed -> "Could not read the current chat. Try Reopen chat again."
            else -> null
        }
        if (status != null) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = onReopen, enabled = canReopen && !reopening) { Text("Reopen chat") }
    }
}

@Composable
private fun PiDraftReview(
    phoneText: String,
    basis: PiDraftBasis?,
    onDiscard: () -> Unit,
    onApply: (PiDraftBasis, String) -> Unit,
) {
    var reviewing by remember(basis, phoneText) { mutableStateOf(false) }
    if (basis == null) {
        Text("Draft kept on this phone. Send is paused until you can review the PC draft.",
            style = MaterialTheme.typography.bodySmall)
    } else {
        TextButton(onClick = { reviewing = true }) { Text("Review PC draft") }
        if (reviewing) {
            AlertDialog(
                onDismissRequest = { reviewing = false },
                title = { Text("Current PC draft") },
                text = {
                    SelectionContainer(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())) {
                        Text(basis.text.ifEmpty { "(Empty draft)" })
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        reviewing = false
                        onApply(basis, phoneText)
                    }) { Text("Use phone draft") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        reviewing = false
                        onDiscard()
                    }) { Text("Keep PC draft") }
                },
            )
        }
    }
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
            PiChatTextSelection {
                Text(text, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun PiAssistantReply(text: String, outcome: PiAssistantOutcome? = null) {
    val hasText = text.isNotBlank()
    if (!hasText && outcome == null) return
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth()) {
        if (hasText) {
            PiChatTextSelection {
                PiChatMarkdown(
                    text,
                    Modifier.fillMaxWidth(),
                    proseStyle = MaterialTheme.typography.bodyLarge,
                    onCopyCode = { context.copyChatText(it, "Code") },
                )
            }
        }
        if (outcome != null) {
            Text(
                when (outcome) {
                    PiAssistantOutcome.LIMIT -> "Model usage limit reached. Try again later."
                    PiAssistantOutcome.ERROR -> "Pi couldn’t finish the reply. Try again."
                    PiAssistantOutcome.ABORTED -> "Pi stopped before finishing the reply."
                    PiAssistantOutcome.TRUNCATED -> "The reply reached its length limit. Ask Pi to continue."
                },
                modifier = Modifier.padding(top = if (hasText) 4.dp else 0.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (hasText) TextButton(onClick = { context.copyChatText(text, "Pi reply") }) { Text("Copy reply") }
    }
}

@Composable
private fun PiChatTextSelection(content: @Composable () -> Unit) {
    val clipboard = LocalClipboard.current
    val sensitiveClipboard = remember(clipboard) {
        object : Clipboard by clipboard {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                clipEntry?.clipData?.markChatClipSensitive()
                clipboard.setClipEntry(clipEntry)
            }
        }
    }
    CompositionLocalProvider(LocalClipboard provides sensitiveClipboard) {
        SelectionContainer(content = content)
    }
}

private fun ClipData.markChatClipSensitive() {
    description.extras = (description.extras ?: PersistableBundle()).apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
}

private fun Context.copyChatText(text: String, label: String) {
    val clipboard = getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    clip.markChatClipSensitive()
    clipboard.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
}

@Composable
private fun PiToolResult(
    message: PiChatMessage,
    initiallyExpanded: Boolean = false,
    beforeCollapse: () -> Unit = {},
) {
    val tool = message.tool?.takeIf { it.isNotBlank() }
    val state = message.toolState
    PiToolCard(
        id = message.id,
        title = if (tool == null) "Tool result" else if (state == null) "Tool result: $tool" else tool,
        output = message.text.takeIf { state == null || it.isNotBlank() },
        initiallyExpanded = initiallyExpanded,
        showOutputPreview = state == null,
        state = state,
        beforeCollapse = beforeCollapse,
    )
}

@Composable
private fun PiToolRunCard(run: PiToolRun) {
    PiToolCard(id = run.id, title = run.tool, output = null, state = run.state)
}

@Composable
private fun PiToolCard(
    id: String,
    title: String,
    output: String?,
    initiallyExpanded: Boolean = false,
    showOutputPreview: Boolean = false,
    state: PiToolState? = null,
    beforeCollapse: () -> Unit = {},
) {
    var expanded by remember(id) { mutableStateOf(initiallyExpanded) }
    val collapse = {
        beforeCollapse()
        expanded = false
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (state != null) PiToolStatus(state)
            if (output != null) {
                if (expanded) {
                    PiChatTextSelection {
                        PiChatMarkdown(output, Modifier.fillMaxWidth())
                    }
                } else if (showOutputPreview) {
                    val preview = remember(output) { output.trim() }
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
}

private val demoAssistantReply = """
    ## Daily export
    The report is written to `reports/daily`.

    - Open the **latest** summary.
    - Check the *archive* for older exports.

    ```sh
    make report
    ls reports/daily
    ```
""".trimIndent()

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
                    PiChatMessage("summary", PiChatRole.ASSISTANT,
                        "## Daily export\nThe report is written to `reports/daily`."),
                    PiChatMessage("limit", PiChatRole.ASSISTANT, "", outcome = PiAssistantOutcome.LIMIT),
                ),
                subagents = listOf("Researcher"),
                activity = PiActivity.WORKING,
                work = PiChatWork(
                    PiCurrentTool("read", "report.toml"), null,
                    listOf(
                        PiSubagent(
                            "running", "Researcher", "Check the report schedule", PiSubagentState.RUNNING, 2,
                            turnsUsed = 3, turnLimit = 8,
                        ),
                        PiSubagent(
                            "completed", "Reviewer", "Find the export path", PiSubagentState.COMPLETED, 3,
                            waitingForAnswer = true,
                        ),
                    ),
                ),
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

@Preview(name = "Assistant reply · Markdown and copy", widthDp = 320)
@Composable
private fun PiAssistantReplyPreview() {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            Box(Modifier.padding(16.dp)) { PiAssistantReply(demoAssistantReply) }
        }
    }
}

@Preview(name = "Composer · idle", widthDp = 400)
@Composable
private fun PiIdleComposerPreview() = PiComposerPreview()

@Preview(name = "Composer · action menu", widthDp = 400)
@Composable
private fun PiComposerMenuPreview() = PiComposerPreview(menuOpen = true)

@Preview(name = "Composer · focused with example model", widthDp = 400)
@Composable
private fun PiFocusedComposerPreview() = PiComposerPreview(focused = true)

@Preview(name = "Composer · expanded with Send", widthDp = 400)
@Composable
private fun PiExpandedComposerPreview() = PiComposerPreview(draft = "Please summarize the report.\n\nInclude the open questions.")

@Preview(name = "Composer · ten-line cap", widthDp = 400)
@Composable
private fun PiCappedComposerPreview() = PiComposerPreview(draft = (1..13).joinToString("\n") { "Draft line $it" })

@Preview(name = "Composer · read-only", widthDp = 400)
@Composable
private fun PiReadOnlyComposerPreview() = PiComposerPreview(draft = "Shared PC draft", canEdit = false)

@Preview(name = "Composer · sending", widthDp = 400)
@Composable
private fun PiSendingComposerPreview() = PiComposerPreview(draft = "Check yesterday’s report.", sending = true)

@Preview(name = "Composer · Working with Stop", widthDp = 400, heightDp = 300)
@Composable
private fun PiWorkingComposerPreview() {
    var requestingStop by remember { mutableStateOf(false) }
    GlowkinTheme(dynamicColor = false) {
        Surface {
            PiChatDetail(
                messages = listOf(PiChatMessage("user", PiChatRole.USER, "Where is the daily export?")),
                subagents = null,
                draft = "Also check the archive.",
                canEdit = true,
                notice = null,
                queued = false,
                onDraftChange = { _, _ -> },
                modifier = Modifier,
                offersSend = true,
                sendFeedback = "Send available when Pi is idle.",
                activity = PiActivity.WORKING,
                stop = PiStopView(PiStopRun("preview", "0".repeat(32)), enabled = !requestingStop, pending = requestingStop),
                onStop = if (requestingStop) null else ({ requestingStop = true }),
                model = "Claude Sonnet 4.6",
                toolRuns = listOf(PiToolRun("running", "grep", PiToolState.RUNNING)),
            )
        }
    }
}

@Composable
private fun PiComposerPreview(
    draft: String = "",
    focused: Boolean = false,
    canEdit: Boolean = true,
    sending: Boolean = false,
    menuOpen: Boolean = false,
) {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (menuOpen) {
                    Surface(
                        shape = composerMenuShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shadowElevation = 6.dp,
                    ) {
                        Box(Modifier.width(180.dp).padding(vertical = 8.dp)) {
                            PiComposerExampleAction {}
                        }
                    }
                }
                if (!canEdit) {
                    Text("Read-only draft. Send on PC.", style = MaterialTheme.typography.bodySmall)
                }
                if (sending) PiSendControls(true, null, null, draft, null, null)
                PiComposer(
                    draft = draft,
                    canEdit = canEdit,
                    syncing = sending,
                    onDraftChange = { _, _ -> },
                    showSend = canEdit && draft.isNotBlank(),
                    onSend = if (sending) null else ({ /* Preview only */ }),
                    initiallyFocused = focused,
                )
            }
        }
    }
}

@Composable
private fun PiWorkingIndicator(tool: PiCurrentTool?, offersStop: Boolean, onStop: (() -> Unit)?) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp)
        Text(
            tool?.activityLabel() ?: "Working…",
            modifier = Modifier.weight(1f, fill = false),
            style = MaterialTheme.typography.terminalMetadata,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (offersStop) {
            TextButton(onClick = { onStop?.invoke() }, enabled = onStop != null,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) { Text("Stop") }
        }
    }
}

private fun PiCurrentTool.activityLabel(): String = when (name) {
    "read" -> target?.let { "Reading $it…" } ?: "Reading a file…"
    "edit" -> target?.let { "Editing $it…" } ?: "Editing a file…"
    "write" -> target?.let { "Writing $it…" } ?: "Writing a file…"
    "bash" -> "Running a command…"
    "subagent" -> "Delegating work…"
    "grep", "find" -> "Searching files…"
    "ls" -> "Listing files…"
    else -> if (name.isBlank()) "Working…" else "Running $name…"
}

@Composable
private fun PiSubagentActivity(agents: List<PiSubagent>) {
    var showDetails by remember { mutableStateOf(false) }
    val active = agents.count { it.state.active }
    val failed = agents.count { it.state == PiSubagentState.FAILED }
    val counts = listOfNotNull(
        "$active active".takeIf { active > 0 },
        "${agents.size - active} recent".takeIf { active < agents.size },
        "$failed failed".takeIf { failed > 0 },
    ).joinToString(", ")
    val latest = agents.first()
    TextButton(onClick = { showDetails = true }, modifier = Modifier.heightIn(min = 48.dp)) {
        Column {
            Text("Subagents · $counts", maxLines = 1, overflow = TextOverflow.Ellipsis)
            val task = latest.task?.takeIf { it.isNotBlank() } ?: latest.type.ifBlank { "Subagent" }
            Text(
                listOfNotNull(latest.statusLabel, latest.turnProgressLabel, task).joinToString(" · "),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
            )
            if (latest.waitingForAnswer) Text(WaitingForAnswerLabel, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text("Subagent activity") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    agents.forEach { agent ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(agent.type.ifBlank { "Subagent" }, style = MaterialTheme.typography.titleSmall)
                            agent.task?.takeIf { it.isNotBlank() }?.let { Text(it) }
                            val progress = agent.turnProgressLabel
                                ?: agent.toolUses?.let { if (it == 1) "1 tool use" else "$it tool uses" }
                            Text(
                                listOfNotNull(agent.statusLabel, progress).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (agent.waitingForAnswer) Text(WaitingForAnswerLabel, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showDetails = false }) { Text("Done") } },
        )
    }
}

private const val WaitingForAnswerLabel = "Waiting for an answer"

private val PiSubagent.turnProgressLabel: String? get() = turnsUsed?.let { used ->
    turnLimit?.let { "$used of $it turns" } ?: if (used == 1) "1 turn" else "$used turns"
}

private val PiSubagent.statusLabel: String get() = when (stopReason) {
    PiSubagentStopReason.TURN_LIMIT -> "Turn limit reached"
    PiSubagentStopReason.CANCELLED -> "Cancelled"
    PiSubagentStopReason.FAILED -> "Failed"
    null -> state.label
}

private val PiSubagentState.label: String get() = when (this) {
    PiSubagentState.QUEUED -> "Queued"
    PiSubagentState.RUNNING -> "Running"
    PiSubagentState.COMPLETED -> "Completed"
    PiSubagentState.STOPPED -> "Stopped"
    PiSubagentState.FAILED -> "Failed"
}

@Composable
internal fun PiStopFeedback(stop: PiStopView) {
    val message = if (stop.pending) "Requesting Stop…" else when (stop.outcome) {
        PiStopOutcome.INVALID -> "Stop rejected. The request was invalid."
        PiStopOutcome.DISABLED -> "Stop rejected. The bridge did not allow it."
        PiStopOutcome.UNSUPPORTED -> "Stop is not supported on this PC."
        PiStopOutcome.STALE -> "Stop not applied. The chat changed or the run is no longer stoppable."
        PiStopOutcome.EXITED -> "Stop rejected. The bridge reports that this Pi instance exited."
        PiStopOutcome.UNCERTAIN -> "Could not confirm whether Pi received Stop. Check the current chat or Pi on the PC."
        PiStopOutcome.ACCEPTED, null -> return
    }
    Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium)
}

@Preview(name = "Tool cards · running, finished, failed", widthDp = 400)
@Composable
private fun PiToolStatesPreview() {
    GlowkinTheme(dynamicColor = false) {
        Surface {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PiToolRunCard(PiToolRun("running", "grep", PiToolState.RUNNING))
                PiToolResult(demoToolResult.copy(tool = "read", toolState = PiToolState.FINISHED))
                PiToolResult(PiChatMessage("failed", PiChatRole.TOOL, "File not found.", "read", PiToolState.FAILED))
            }
        }
    }
}

@Composable
private fun PiToolStatus(state: PiToolState) {
    val label = when (state) {
        PiToolState.RUNNING -> "Running"
        PiToolState.FINISHED -> "Finished"
        PiToolState.FAILED -> "Failed"
    }
    val colors = MaterialTheme.colorScheme
    Text(label, style = MaterialTheme.typography.bodySmall,
        color = if (state == PiToolState.FAILED) colors.error else colors.onSurfaceVariant)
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
