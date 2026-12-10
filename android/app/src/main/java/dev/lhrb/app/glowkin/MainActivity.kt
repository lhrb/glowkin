package dev.lhrb.app.glowkin

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberDecoratedNavEntries
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import dagger.hilt.android.AndroidEntryPoint
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionController
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiChatReopen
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
    private var recovering by mutableStateOf(true)
    private var stopCount by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        connection.attachActivity()
        setContent {
            GlowkinTheme {
                AppNavigation()
            }
        }
    }

    @Composable
    private fun AppNavigation() {
        val backStack = rememberNavBackStack(Agents)
        var reconnectRequested by remember { mutableStateOf(false) }
        var closeRequest by remember { mutableStateOf<CloseWindowPrompt?>(null) }
        var closing by remember { mutableStateOf(false) }
        var closeFailure by remember { mutableStateOf<String?>(null) }
        val active = backStack.last()
        val view = LocalView.current
        val goBack: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    SoftwareKeyboardControllerCompat(view).hide()
                    leaveDetail()
                    backStack.removeLastOrNull()
                }
                BridgeSettings -> if (state.status == ConnectionStatus.CONNECTED) {
                    reconnectRequested = false
                    backStack.removeLastOrNull()
                }
            }
        }
        val openConnection: () -> Unit = {
            when (backStack.last()) {
                is PaneDetail -> {
                    leaveDetail()
                    backStack[backStack.lastIndex] = BridgeSettings
                }
                Agents -> backStack.add(BridgeSettings)
            }
        }

        val askToClose: (CloseWindowTarget, String) -> Unit = { target, name ->
            SoftwareKeyboardControllerCompat(view).hide()
            closeFailure = null
            closeRequest = CloseWindowPrompt(target, name)
        }

        LaunchedEffect(stopCount) {
            // Stopping the Activity invalidates the controller's completion callback.
            if (closing) {
                closing = false
                closeFailure = closeWindowFailure(ChangeOutcome.UNCERTAIN)
            }
        }
        LaunchedEffect(state.status, reconnectRequested) {
            if (reconnectRequested && state.status == ConnectionStatus.CONNECTED) {
                reconnectRequested = false
                if (backStack.last() == BridgeSettings) goBack()
            }
        }

        // Recovery is a connection gate, not a second history. Keep Agents' entry state behind it.
        val entries = rememberDecoratedNavEntries(
            backStack = if (active == Agents && recovering) backStack + BridgeSettings else backStack,
            entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator()),
            entryProvider = entryProvider {
                entry<Agents> {
                    DestinationScaffold(topBar = { AgentListHeader(onConnection = openConnection) }) { modifier ->
                        val shown = state
                        AgentList(
                            shown, mutating, storageError, rememberLazyListState(),
                            onRefresh = connection::retry,
                            onCloseWindow = askToClose,
                            onStartAgent = { anchor ->
                                if (backStack.last() == Agents && !recovering) connection.startAgent(shown, anchor)
                            },
                            onSelectPane = { _, target ->
                                if (backStack.last() == Agents && !recovering && connection.selectPane(shown, target)) {
                                    backStack.add(PaneDetail(target.windowId, target.paneId))
                                }
                            },
                            modifier = modifier,
                        )
                    }
                }
                entry<BridgeSettings> {
                    DestinationScaffold(
                        topBar = {
                            AppHeader(
                                title = "PC bridge",
                                onBack = goBack.takeIf {
                                    backStack.last() == BridgeSettings && state.status == ConnectionStatus.CONNECTED
                                },
                            )
                        },
                    ) { modifier ->
                        ConnectionScreen(
                            state, storageError, mutating,
                            onReplace = { host, port ->
                                connection.replace(host, port)
                                reconnectRequested = true
                            },
                            onRetry = {
                                connection.retry()
                                reconnectRequested = true
                            },
                            onDisconnect = {
                                reconnectRequested = false
                                recovering = true
                                connection.disconnect()
                            },
                            modifier = modifier,
                        )
                    }
                }
                entry<PaneDetail> { destination ->
                    PaneDestination(destination, onBack = goBack, onConnection = openConnection, onCloseWindow = askToClose)
                }
            },
        )
        val connectionGate = when (active) {
            Agents -> recovering
            BridgeSettings -> state.status != ConnectionStatus.CONNECTED
            else -> false
        }
        NavDisplay(
            // At the gate there is no in-app Back destination; system Back leaves the app.
            entries = if (connectionGate) entries.takeLast(1) else entries,
            onBack = goBack,
        )
        closeRequest?.let { request ->
            val dismiss = { if (!closing) closeRequest = null }
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("Close ‘${request.name}’?") },
                text = { Text(closeFailure ?: if (closing) "Closing window…" else "This will stop Pi and close its terminal.") },
                confirmButton = {
                    if (closeFailure == null) {
                        TextButton(enabled = !closing && !mutating, onClick = {
                            closing = true
                            val origin = backStack.last()
                            connection.closeWindow(request.target) { outcome ->
                                closing = false
                                closeFailure = closeWindowFailure(outcome)
                                if (outcome == ChangeOutcome.APPLIED) {
                                    closeRequest = null
                                    if (origin is PaneDetail && backStack.last() == origin) goBack()
                                }
                            }
                        }) { Text("Close window", color = if (!closing && !mutating) MaterialTheme.colorScheme.error else Color.Unspecified) }
                    }
                },
                dismissButton = {
                    TextButton(onClick = dismiss, enabled = !closing) { Text(if (closeFailure == null) "Cancel" else "Dismiss") }
                },
            )
        }
    }

    @Composable
    private fun PaneDestination(
        destination: PaneDetail,
        onBack: () -> Unit,
        onConnection: () -> Unit,
        onCloseWindow: (CloseWindowTarget, String) -> Unit,
    ) {
        val pane = preview.takeIf {
            val target = it.selection?.target
            target?.windowId == destination.windowId && target.paneId == destination.paneId
        }
        val chosen = pane?.selection
        val workspace = state.snapshot?.workspace as? Workspace.Ready
        val title = workspace?.takeIf {
            chosen != null && it.target == chosen.target.session && state.snapshot?.revision == chosen.revision
        }?.windows?.firstOrNull { it.id == destination.windowId && it.paneId == destination.paneId }?.name
        val terminal = pane?.terminal
        if (chosen != null && terminal != null) {
            TerminalScreen(
                title = title ?: "Terminal",
                pane = terminal,
                showInput = state.endpoint == chosen.endpoint && state.snapshot?.revision == chosen.revision &&
                    state.snapshot?.terminalInputEnabled == true,
                canInput = !mutating && chosen.allowsTerminalInput(state),
                onEdit = { connection.editTerminalDraft(chosen, it) },
                onSubmit = { connection.submitTerminal(chosen) },
                onKey = { connection.sendTerminalKey(chosen, it) },
                onBack = onBack,
            )
            return
        }
        val closeTarget = pane?.closeWindowTarget(state)
        DestinationScaffold(
            topBar = {
                AppHeader(title ?: "Pi conversation", onBack) {
                    PaneActions(
                        onConnection = onConnection,
                        onClose = closeTarget?.takeUnless { mutating }?.let { target ->
                            { onCloseWindow(target, title ?: "Pi window") }
                        },
                    )
                }
            },
        ) { modifier ->
            if (pane == null) {
                // A restored key cannot authorize attaching to whatever is now running in this pane.
                AgentEntryStatus(null, state.error, modifier, selectionLost = true) {}
            } else {
                PaneTabs(pane, modifier)
            }
        }
    }

    @Composable
    private fun PaneTabs(pane: PanePreview, modifier: Modifier) {
        val target = pane.liveWorkspaceTarget(state)
        val changes = pane.changes
        val history = pane.history
        val view = LocalView.current
        val chosen = pane.selection
        // Keep History selected through a disconnect or exit; the controller still invalidates its reads.
        key(chosen?.endpoint, chosen?.target, chosen?.revision) {
            var tab by remember { mutableStateOf(PiPaneTab.CHAT) }
            var selectedPath by remember(changes?.snapshot, target) { mutableStateOf<String?>(null) }
            val chatState = key(chosen, pane.chat?.instanceId) { rememberSaveableStateHolder() }
            val needsRead = changes == null || (changes.committed && changes.snapshot == null &&
                changes.request == null && changes.readFailure == null)
            LaunchedEffect(tab, target, needsRead) {
                if (tab == PiPaneTab.CHANGES && target != null && needsRead) connection.refreshGitChanges(target)
            }
            LaunchedEffect(tab, target, chosen) {
                if (tab == PiPaneTab.HISTORY && chosen != null && target != null) connection.refreshPiHistory(chosen, target)
            }
            fun selectTab(next: PiPaneTab) {
                if (tab != next) SoftwareKeyboardControllerCompat(view).hide()
                selectedPath = null
                tab = next
            }
            LaunchedEffect(history?.notice) {
                if (history?.notice == PiHistoryNotice.SUCCEEDED && tab == PiPaneTab.HISTORY) selectTab(PiPaneTab.CHAT)
            }
            BackHandler(enabled = tab != PiPaneTab.CHAT) {
                if (tab == PiPaneTab.CHANGES && selectedPath != null) selectedPath = null else selectTab(PiPaneTab.CHAT)
            }
            Column(modifier.fillMaxSize()) {
                if (target != null || tab != PiPaneTab.CHAT) {
                    PiPaneTabs(tab, changes?.snapshot?.files?.size?.takeIf { target != null },
                        canOpenChanges = target != null || tab == PiPaneTab.CHANGES,
                        canOpenHistory = target != null || tab == PiPaneTab.HISTORY,
                        onSelect = ::selectTab)
                }
                when (tab) {
                    PiPaneTab.CHAT -> chatState.SaveableStateProvider("chat") { PaneContent(pane, Modifier.weight(1f)) }
                    PiPaneTab.HISTORY -> LivePiHistory(
                        history = history,
                        live = target != null,
                        exited = pane.route == PiPaneRoute.Exited,
                        inputEnabled = pane.chat?.snapshot?.inputEnabled == true,
                        canContinue = pane.historyDraft(state, mutating) != null,
                        onRefresh = {
                            if (chosen != null && target != null) connection.refreshPiHistory(chosen, target, checkAgain = true)
                        },
                        onContinue = { snapshot, id, summarize ->
                            if (chosen != null && target != null) connection.navigatePiHistory(chosen, target, snapshot, id, summarize)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PiPaneTab.CHANGES -> {
                        val snapshot = changes?.snapshot
                        LivePiChanges(
                            changes = changes,
                            live = target != null,
                            selectedPath = selectedPath,
                            onSelectFile = { selectedPath = it },
                            onSelectPaths = { paths ->
                                if (target != null && snapshot != null) connection.selectGitPaths(target, snapshot, paths)
                            },
                            onMessage = { if (target != null) connection.editGitMessage(target, it) },
                            onRefresh = { if (target != null) connection.refreshGitChanges(target) },
                            onCommit = {
                                if (target != null && snapshot != null) {
                                    SoftwareKeyboardControllerCompat(view).hide()
                                    connection.commitGitChanges(target, snapshot)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun PaneContent(pane: PanePreview, modifier: Modifier) {
        val chat = pane.chat
        val snapshot = chat?.snapshot
        val chosen = pane.selection
        val newSessionDraft = pane.newSessionDraft(state, mutating)
        val sessionFeedback: @Composable () -> Unit = {
            PiNewSessionFeedback(
                pane.requestingSession, pane.newSessionOutcome,
                reopening = pane.chatReopen == PiChatReopen.READING,
                reopenFailed = pane.chatReopen == PiChatReopen.FAILED,
                canReopen = !mutating && chosen?.reopenRevision(state) != null,
                onReopen = { if (chosen != null) connection.reopenPiChat(chosen) },
            )
        }
        val recovery = pane.draft?.recovery
        val discardRecovery = { if (chosen != null) connection.discardDraftRecovery(chosen) }
        val reviewed = (pane.sendNotice as? PiSendNotice.Unconfirmed)?.attempt
        val stopTracking: (() -> Unit)? = if (chosen != null && reviewed != null && !mutating) {
            { connection.stopTrackingSend(chosen, reviewed) }
        } else null
        val onStop: (() -> Unit)? = pane.stop.run?.let { run ->
            if (chosen != null && pane.stop.enabled) ({ connection.stopPiRun(chosen, run) }) else null
        }
        if (chat != null && snapshot != null) {
            val view = LocalView.current
            val settingsTarget = pane.modelSettingsTarget(state)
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
                    PiChatMessage(it.id, role, it.text, it.tool, it.toolState, it.outcome)
                }
            }
            key(chosen) {
                PiChatDetail(
                    messages = messages,
                    subagents = liveSnapshot?.subagents,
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
                    syncingDraft = pane.settingModel,
                    // A native edit can publish a pending draft before the next Compose frame.
                    waitForDraftOnSend = { preview.selection === chosen && preview.waitingToSendDraft(state, mutating) },
                    draftRecovery = recovery,
                    onDiscardDraftRecovery = discardRecovery,
                    queued = snapshot.queued,
                    activity = liveSnapshot?.activity,
                    work = liveSnapshot?.work,
                    onStop = onStop,
                    stop = pane.stop,
                    model = liveSnapshot?.model,
                    modelPicker = if (chosen != null && (settingsTarget != null || pane.modelPicker != null)) {
                        {
                            DisposableEffect(chosen) {
                                onDispose { connection.closePiModelPicker(chosen) }
                            }
                            PiModelPicker(
                                picker = pane.modelPicker,
                                modelLabel = liveSnapshot?.model,
                                live = settingsTarget != null,
                                canChoose = !mutating && snapshot.canChangeModelSettings && !pane.syncingDraft &&
                                    !pane.stop.pending && pane.sendNotice != PiSendNotice.HandedToPi,
                                onOpen = {
                                    SoftwareKeyboardControllerCompat(view).hide()
                                    connection.openPiModelPicker(chosen)
                                },
                                onChoose = { revision, choice -> connection.choosePiModelSetting(chosen, revision, choice) },
                                onClose = { connection.closePiModelPicker(chosen) },
                            )
                        }
                    } else null,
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
                    commands = pane.commands,
                    commandSendReady = chosen?.matches(state) == true && !state.needsReconciliation &&
                        !mutating && !pane.syncingDraft && liveSnapshot?.inputEnabled == true &&
                        liveSnapshot.activity == PiActivity.IDLE && !liveSnapshot.queued,
                    showNewSession = liveSnapshot != null,
                    onNewSession = if (chosen != null && newSessionDraft != null) {
                        { connection.newPiSession(chosen, newSessionDraft) }
                    } else null,
                    sessionActionsLocked = pane.sessionActionsLocked,
                    sessionFeedback = sessionFeedback,
                )
            }
        } else if (pane.sessionActionsLocked) {
            Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                sessionFeedback()
            }
        } else AgentEntryStatus(pane.route, state.error, modifier) {
            sessionFeedback()
            PiStopFeedback(pane.stop)
            if (recovery != null) PiDraftRecovery(recovery, discardRecovery)
            pane.commands?.let { commands ->
                PiCommandFeedback(commands)
                commands.view.text?.takeIf { it.isNotEmpty() }?.let {
                    Text("Phone-only command input", style = MaterialTheme.typography.bodySmall)
                    SelectionContainer(Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState())) { Text(it) }
                }
            }
            PiSendControls(
                sending = pane.sending,
                notice = pane.sendNotice,
                feedback = null,
                draft = null,
                onSend = null,
                onStopTracking = stopTracking,
            )
        }
    }

    private fun renderConnection(current: ConnectionState, error: String?, busy: Boolean, pane: PanePreview) {
        state = current
        storageError = error
        mutating = busy
        preview = pane
        when {
            current.status == ConnectionStatus.CONNECTED -> recovering = false
            current.error != null && pane.selection == null -> recovering = true
        }
    }

    private fun leaveDetail() {
        connection.clearPane()
        preview = PanePreview()
    }

    override fun onStart() { super.onStart(); connection.start(::renderConnection) }
    override fun onStop() {
        connection.stop()
        stopCount++
        super.onStop()
    }
}

@Composable
private fun DestinationScaffold(topBar: @Composable () -> Unit, content: @Composable (Modifier) -> Unit) {
    Scaffold(modifier = Modifier.fillMaxSize().imePadding(), topBar = topBar) { padding ->
        content(Modifier.padding(padding).consumeWindowInsets(padding))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppHeader(title: String, onBack: (() -> Unit)?, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), contentDescription = "Back to agents")
                }
            }
        },
        actions = actions,
    )
}

@Composable
private fun PaneActions(onConnection: () -> Unit, onClose: (() -> Unit)?) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = "Conversation actions")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Close window…") },
                enabled = onClose != null,
                onClick = { expanded = false; onClose?.invoke() },
            )
            DropdownMenuItem(text = { Text("Connection") }, onClick = { expanded = false; onConnection() })
        }
    }
}

private data class CloseWindowPrompt(val target: CloseWindowTarget, val name: String)

private fun closeWindowFailure(outcome: ChangeOutcome): String? = when (outcome) {
    ChangeOutcome.APPLIED -> null
    ChangeOutcome.TARGET_UNAVAILABLE -> "The window or Pi instance changed. Refresh the agent list before trying again."
    ChangeOutcome.REJECTED -> "The bridge rejected the close. Check that closing windows is enabled on the PC."
    ChangeOutcome.UNCERTAIN, ChangeOutcome.RECONCILIATION_REQUIRED ->
        "Could not confirm the close. Check the agent list or the PC before trying again."
    ChangeOutcome.NOT_CONNECTED -> "The bridge is not connected. Reconnect before trying again."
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
    selectionLost: Boolean = false,
    recovery: @Composable () -> Unit,
) {
    val (title, detail) = if (selectionLost) {
        "Pi conversation unavailable" to "Go back and select the window again."
    } else when (route) {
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
            snapshot.activity == PiActivity.RESPOND_ON_PC -> snapshot.work?.promptTitle
                ?.takeIf { pause == null && it.isNotBlank() }?.let { "Respond on PC: $it" } ?: "Respond on PC"
            snapshot.activity == PiActivity.COMPACTING -> "Pi is compacting. Draft editing paused."
            !snapshot.inputEnabled -> "Read-only bridge. Edit the draft on the PC."
            else -> null
        }
    }
