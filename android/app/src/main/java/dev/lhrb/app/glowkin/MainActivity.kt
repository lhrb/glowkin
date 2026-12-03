package dev.lhrb.app.glowkin

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import dagger.hilt.android.AndroidEntryPoint
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: ConnectionViewModel by viewModels()
    private val connection: ConnectionController get() = viewModel.connection
    private var state by mutableStateOf(ConnectionState())
    private var storageError by mutableStateOf<String?>(null)
    private var mutating by mutableStateOf(false)
    private var preview by mutableStateOf(PanePreview())
    private var previewProtected = false
    private var paneName by mutableStateOf<String?>(null)
    private var recovering by mutableStateOf(true)
    private var connectionRequested by mutableStateOf(false)
    private var reconnectRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        connectionRequested = savedInstanceState?.getBoolean("connectionRequested") == true
        connection.attachActivity()
        setContent {
            GlowkinTheme {
                // Keep overview position while its composition is replaced by another page.
                val listState = rememberLazyListState()
                val overviewState = rememberSaveableStateHolder()
                val showConnection = recovering || connectionRequested
                val canCloseConnection = connectionRequested && !recovering && state.status == ConnectionStatus.CONNECTED
                val selectedName = paneName
                val view = LocalView.current
                val returnToOverview = {
                    if (paneName != null) {
                        SoftwareKeyboardControllerCompat(view).hide()
                        leaveDetail()
                    } else {
                        closeConnectionPage()
                    }
                }
                BackHandler(enabled = selectedName != null || canCloseConnection, onBack = returnToOverview)
                Scaffold(
                    modifier = Modifier.fillMaxSize().imePadding(),
                    topBar = {
                        if (!showConnection && selectedName == null) {
                            AgentListHeader(onConnection = { connectionRequested = true })
                        } else {
                            AppHeader(
                                title = if (showConnection) "PC bridge" else selectedName.orEmpty(),
                                onBack = returnToOverview.takeIf { selectedName != null || canCloseConnection },
                                onConnection = if (showConnection) null else {
                                    {
                                        if (paneName != null) leaveDetail()
                                        connectionRequested = true
                                    }
                                },
                            )
                        }
                    },
                ) { padding ->
                    val modifier = Modifier.padding(padding).consumeWindowInsets(padding)
                    val pane = preview
                    val chat = pane.chat
                    val snapshot = chat?.snapshot
                    val chosen = pane.selection
                    val recovery = pane.draft?.recovery
                    val discardRecovery = { if (chosen != null) connection.discardDraftRecovery(chosen) }
                    val reviewed = (pane.sendNotice as? PiSendNotice.Unconfirmed)?.attempt
                    val stopTracking: (() -> Unit)? = if (chosen != null && reviewed != null && !mutating) {
                        { connection.stopTrackingSend(chosen, reviewed) }
                    } else null
                    when {
                        showConnection -> ConnectionScreen(
                            state, storageError, mutating,
                            onReplace = { host, port ->
                                connection.replace(host, port)
                                reconnectRequested = true
                            },
                            onRetry = {
                                reconnectRequested = true
                                connection.retry()
                            },
                            onDisconnect = {
                                reconnectRequested = false
                                recovering = true
                                connection.disconnect()
                            },
                            modifier = modifier,
                        )
                        selectedName != null && chat != null && snapshot != null -> {
                            val sendable = pane.sendablePiDraft(state)
                            val onSend: (() -> Boolean)? = if (chosen != null && sendable != null && !mutating &&
                                pane.sendNotice != PiSendNotice.HandedToPi && (reviewed == null || sendable.basis.text == reviewed.text)) {
                                { connection.sendPiDraft(chosen, sendable, reviewed) }
                            } else null
                            val offersSend = pane.offersComposerSend
                            // An unavailable read can retain the transcript, but not live indicators.
                            val liveSnapshot = snapshot.takeIf { chat.pause == null }
                            val messages = remember(snapshot.messages) {
                                snapshot.messages.map {
                                    val role = when (it.role) {
                                        ChatRole.USER -> PiChatRole.USER
                                        ChatRole.ASSISTANT -> PiChatRole.ASSISTANT
                                        ChatRole.TOOL -> PiChatRole.TOOL
                                    }
                                    PiChatMessage(it.id, role, it.text, it.tool, it.toolState)
                                }
                            }
                            key(chosen) {
                                PiChatDetail(
                                    messages = messages,
                                    subagents = snapshot.subagents,
                                    draft = if (pane.draft?.link == DraftLink.LIVE) pane.draft.text else snapshot.draft,
                                    canEdit = pane.draft?.editable == true && !mutating,
                                    notice = when (pane.draft?.link) {
                                        DraftLink.UNSUPPORTED -> chat.notice ?: "Live draft unavailable. Update the PC bridge and Pi extension."
                                        DraftLink.DISCONNECTED -> chat.notice ?: "Draft sync disconnected. Checking the same Pi draft…"
                                        DraftLink.CONNECTING -> when (snapshot.activity) {
                                            PiActivity.RESPOND_ON_PC, PiActivity.COMPACTING -> chat.notice
                                            else -> "Connecting draft sync…"
                                        }
                                        DraftLink.LIVE -> chat.notice
                                        null -> chat.notice
                                    },
                                    pendingDraft = pane.syncingDraft,
                                    // A native edit can publish a pending draft before the next Compose frame.
                                    waitForDraftOnSend = { preview.selection === chosen && preview.waitingToSendDraft(state, mutating) },
                                    draftRecovery = recovery,
                                    onDiscardDraftRecovery = discardRecovery,
                                    queued = snapshot.queued,
                                    activity = liveSnapshot?.activity,
                                    model = liveSnapshot?.model,
                                    toolRuns = liveSnapshot?.toolRuns.orEmpty(),
                                    onDraftChange = { before, text ->
                                        if (chosen != null) connection.editPiDraft(chosen, before, text)
                                    },
                                    modifier = modifier,
                                    offersSend = offersSend,
                                    sendDraft = pane.draft?.frame?.text?.takeIf { pane.draft.link == DraftLink.LIVE && chat.pause == null },
                                    sending = pane.sending,
                                    sendNotice = pane.sendNotice,
                                    sendFeedback = pane.sendFeedback ?: if (offersSend &&
                                        (snapshot.activity == PiActivity.WORKING || snapshot.queued)) "Send available when Pi is idle." else null,
                                    onSend = onSend,
                                    onStopTrackingSend = stopTracking,
                                )
                            }
                        }
                        selectedName != null -> AgentEntryStatus(pane.route, state.error, modifier) {
                            if (recovery != null) PiDraftRecovery(recovery, discardRecovery)
                            PiSendControls(
                                sending = pane.sending,
                                notice = pane.sendNotice,
                                feedback = null,
                                draft = null,
                                onSend = null,
                                onStopTracking = stopTracking,
                            )
                        }
                        else -> overviewState.SaveableStateProvider("overview") {
                            AgentList(
                                state, mutating, storageError, listState,
                                onRefresh = connection::retry,
                                onSelectPane = { window, target ->
                                    if (connection.selectPane(state, target)) paneName = window.name
                                },
                                modifier = modifier,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun renderConnection(current: ConnectionState, error: String?, busy: Boolean, pane: PanePreview) {
        if (pane.selection != null && !previewProtected) {
            // Protect chat and drafts before the first read reaches composition.
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            previewProtected = true
        }
        state = current
        storageError = error
        mutating = busy
        preview = pane
        when {
            current.status == ConnectionStatus.CONNECTED -> {
                recovering = false
                if (reconnectRequested) closeConnectionPage()
            }
            current.error != null && paneName == null -> recovering = true
        }
    }

    private fun closeConnectionPage() {
        connectionRequested = false
        reconnectRequested = false
    }

    private fun leaveDetail() {
        connection.clearPane()
        preview = PanePreview()
        paneName = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("connectionRequested", connectionRequested)
    }

    override fun onStart() { super.onStart(); connection.start(::renderConnection) }
    override fun onStop() { connection.stop(); super.onStop() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppHeader(title: String, onBack: (() -> Unit)?, onConnection: (() -> Unit)?) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = "Back to agents")
                }
            }
        },
        actions = {
            if (onConnection != null) TextButton(onClick = onConnection) { Text("Connection") }
        },
    )
}

@Composable
private fun ConnectionScreen(
    state: ConnectionState,
    storageError: String?,
    mutating: Boolean,
    onReplace: (String, Int) -> Unit,
    onRetry: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier,
) {
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("8787") }
    var inputError by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.endpoint) {
        state.endpoint?.let { host = it.host; port = it.port.toString() }
    }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(when (state.status) {
            ConnectionStatus.CONNECTING -> "Connecting…"
            ConnectionStatus.CONNECTED -> "Connected"
            ConnectionStatus.DISCONNECTED -> "Disconnected"
        }, style = MaterialTheme.typography.titleMedium, fontFamily = PlexMono)
        state.endpoint?.let {
            Text("Saved endpoint: ${it.host} · port ${it.port}", style = MaterialTheme.typography.terminalMetadata)
        }
        val error = inputError ?: storageError ?: when (state.error) {
            ConnectionError.UNREACHABLE -> "Cannot reach the bridge. Check its address and port, PC server, firewall, and WLAN or Tailscale connection; then retry."
            ConnectionError.PROTOCOL -> "This endpoint is not a compatible v1 bridge. Check the port and update or restart the PC bridge; then retry."
            null -> null
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.uncertainMessage?.let { Text(it) }
        val addressStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = PlexMono)
        OutlinedTextField(
            host, { host = it; inputError = null },
            label = { Text("Hostname or IP address") },
            textStyle = addressStyle,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            port, { port = it; inputError = null },
            label = { Text("Port") },
            textStyle = addressStyle,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = {
            try {
                onReplace(host, port.toIntOrNull() ?: throw InvalidEndpoint())
                inputError = null
            } catch (failure: InvalidEndpoint) { inputError = failure.message }
        }) { Text(if (state.endpoint == null) "Save and connect" else "Replace and connect") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onRetry, enabled = state.endpoint != null && !mutating) { Text("Retry") }
            OutlinedButton(onClick = onDisconnect, enabled = state.endpoint != null) { Text("Disconnect") }
        }
        state.snapshot?.let {
            Text(if (state.stale) "Stale snapshot — not current PC state" else "Current bridge snapshot",
                style = MaterialTheme.typography.terminalMetadata)
            Text("Bridge revision: ${it.revision}", style = MaterialTheme.typography.terminalMetadata)
        }
        Text("Disconnection does not stop PC work or confirm whether a send succeeded.")
        Text("Use trusted networks only. The unauthenticated bridge lets any reachable peer read chat, drafts, and eligible panes. Enabling input also allows PC control. Restrict access with firewall or Tailscale policy; never expose publicly.")
    }
}

internal val ConnectionState.uncertainMessage: String?
    get() = "The Pi draft may have changed. Check it on the PC.".takeIf { changeOutcome == ChangeOutcome.UNCERTAIN }

@Composable
private fun AgentEntryStatus(
    route: PiPaneRoute?,
    error: ConnectionError?,
    modifier: Modifier,
    recovery: @Composable () -> Unit,
) {
    val (title, detail) = when (route) {
        PiPaneRoute.NoStructuredChat -> "No structured chat" to
            "Start Pi with the pi-chat extension in this tmux window. If it is already loaded, update the PC bridge. Go back and select the window again."
        PiPaneRoute.Exited -> "Pi exited" to
            "This conversation has ended. Go back to choose a window."
        is PiPaneRoute.Chat -> when (route.pause) {
            PiChatPause.UNCERTAIN -> "Draft update uncertain" to "Check the draft on the PC. Waiting for a fresh Pi read."
            PiChatPause.UNAVAILABLE -> "Pi conversation unavailable" to when (error) {
                ConnectionError.UNREACHABLE -> "Cannot reach the PC bridge. Check Connection or go back to choose a window."
                ConnectionError.PROTOCOL -> "Check or update the PC bridge in Connection, or go back to choose a window."
                null -> "Checking only this target. Check Pi and the bridge on the PC, or go back to choose a window."
            }
            else -> "Checking for Pi…" to "Looking for structured chat in this window."
        }
        null -> "Checking for Pi…" to "Looking for structured chat in this window."
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(detail, style = MaterialTheme.typography.bodyMedium)
        recovery()
    }
}

private val PanePreview.syncingDraft: Boolean
    get() = draft?.pending != null || chat?.pause == PiChatPause.SYNCING

// Keep the affordance during sync without offering a real send or resend.
private val PanePreview.offersComposerSend: Boolean
    get() = offersSend || (chat?.pause == PiChatPause.SYNCING && supportsLiveSend)

private fun PanePreview.waitingToSendDraft(state: ConnectionState, mutating: Boolean): Boolean {
    if (!syncingDraft || !offersComposerSend || mutating || state.needsReconciliation ||
        selection?.matches(state) != true || sendNotice is PiSendNotice.Unconfirmed || sendNotice == PiSendNotice.HandedToPi) return false
    val draft = draft ?: return false
    if (!draft.editable || draft.text?.isNotBlank() != true) return false
    val frame = draft.frame ?: return false
    val chat = chat ?: return false
    val snapshot = chat.snapshot ?: return false
    if (chat.notice != null) return false
    // The first characters have no sendable PC baseline yet, even if Pi is idle.
    return frame.sendable || (frame.text?.isBlank() == true && snapshot.activity == PiActivity.IDLE && !snapshot.queued)
}

private val PiPaneRoute.Chat.notice: String?
    get() = when (pause) {
        PiChatPause.UNAVAILABLE -> "Pi conversation unavailable"
        PiChatPause.CONFLICT -> "Pi changed on the PC. Waiting for the current draft."
        PiChatPause.UNCERTAIN -> "Draft update uncertain. Waiting for a fresh Pi read."
        PiChatPause.INPUT_DISABLED -> "Draft editing was rejected. Checking the current draft."
        PiChatPause.SYNCING, null -> when {
            snapshot == null -> "Checking for Pi…"
            snapshot.activity == PiActivity.RESPOND_ON_PC -> "Respond on PC"
            snapshot.activity == PiActivity.COMPACTING -> "Pi is compacting. Draft editing paused."
            !snapshot.inputEnabled -> "Read-only bridge. Edit the draft on the PC."
            else -> null
        }
    }
