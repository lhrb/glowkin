package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import android.os.SystemClock
import android.util.Log
import dev.lhrb.app.glowkin.bridge.BridgeLifecycle
import dev.lhrb.app.glowkin.bridge.BridgeRuntime
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectLaunch
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents.AgentListActions
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents.AgentListResult
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes.ChangesActions
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.ChatActions
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat.PiComposerCommands
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.history.HistoryActions
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalActions
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalPane
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.terminal.TerminalStatus
import dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.workspace.domain.*
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

// Each selection is distinct, even A → B → A or across foreground epochs.
internal class PaneSelection(
    val endpoint: Endpoint,
    val target: PaneTarget,
    val revision: String,
    route: PiPaneRoute = PiPaneRoute.Chat(),
    val sync: PiDraftSync = PiDraftSync(),
    val opening: Boolean = false, // Only an explicit row tap can acknowledge unread.
    val sessionChange: PiNewSessionTransition = PiNewSessionTransition(),
    val reopenRead: Boolean = false,
    val terminal: Boolean = false,
) {
    val uiKey = Any()
    var terminalRead: TerminalRead? = null // Worker only. Pi detection stays sticky across foreground epochs.
    var readStarted = false // Worker only; a poll already in progress may read first.
    @Volatile var route = route // Written by the network lease holder.

    fun matches(state: WorkspaceState): Boolean =
        state.endpoint == endpoint && state.snapshot?.revision == revision && state.canRead(target)

    fun freshMode(state: WorkspaceState): PaneMode? {
        if (state.endpoint != endpoint || state.snapshot?.revision != revision || state.needsReconciliation) return null
        return state.readablePane(target)?.mode
    }

    fun allowsTerminalInput(state: WorkspaceState): Boolean =
        terminal && state.snapshot?.terminalInputEnabled == true &&
            freshMode(state)?.let { it != PaneMode.PI } == true

    fun confirmsCommandRoute(state: WorkspaceState, instance: String): Boolean {
        val chat = route as? PiPaneRoute.Chat ?: return false
        return matches(state) && !state.needsReconciliation && chat.pause == null &&
            chat.instanceId == instance && chat.snapshot?.instanceId == instance
    }

    fun liveStopRun(state: WorkspaceState): PiStopRun? =
        (route as? PiPaneRoute.Chat)?.takeIf { matches(state) && !state.needsReconciliation }?.stoppableRun

    fun newSessionDraft(state: WorkspaceState, draft: PiDraftView?): PiDraftBasis? =
        (route as? PiPaneRoute.Chat)?.takeIf { matches(state) && !state.needsReconciliation }
            ?.emptyDraftForNewSession(draft)

    fun reopenRevision(state: WorkspaceState): String? = state.snapshot?.revision?.takeIf {
        sessionChange.outcome?.requiresReopen == true && state.endpoint == endpoint &&
            !state.needsReconciliation && state.canRead(target)
    }

    fun freshChatForReopen(state: WorkspaceState): PaneSelection? = reopenRevision(state)?.let {
        PaneSelection(endpoint, target, it, sessionChange = PiNewSessionTransition(sessionChange.outcome), reopenRead = true)
    }

    fun chatReadRoute(explicitReopen: Boolean): PiPaneRoute.Chat? = (route as? PiPaneRoute.Chat)?.takeIf {
        // During the marker gap, only another explicit tap may read without an instance binding.
        !reopenRead || it.instanceId != null || explicitReopen
    }

    companion object {
        fun forOpen(shown: WorkspaceState, current: WorkspaceState, target: PaneTarget): PaneSelection? {
            val endpoint = shown.endpoint ?: return null
            val revision = shown.snapshot?.revision ?: return null
            val pane = shown.readablePane(target) ?: return null
            val terminal = pane.mode == PaneMode.TERMINAL
            val chosen = PaneSelection(endpoint, target, revision, opening = !terminal, terminal = terminal)
            if (chosen.freshMode(shown) == null) return null
            val latest = chosen.freshMode(current) ?: return null
            return chosen.takeIf { terminal == (latest == PaneMode.TERMINAL) }
        }
    }
}

// Main-owned. Survives foreground epochs, independent of the old chat read or inventory.
internal class PiNewSessionTransition(var outcome: PiNewSessionOutcome? = null) {
    var reopenStatus: PiChatReopen? = null
}

internal enum class PiChatReopen { READING, FAILED }

internal data class PanePreview(
    val selection: PaneSelection? = null,
    val route: PiPaneRoute? = null,
    val draft: PiDraftView? = null,
    val sending: Boolean = false,
    val sendNotice: PiSendNotice? = null,
    val sendFeedback: String? = null,
    val unsupportedSendEpoch: String? = null,
    val commands: PiComposerCommands? = null,
    val requestingSession: Boolean = false,
    val chatReopen: PiChatReopen? = null,
    val newSessionOutcome: PiNewSessionOutcome? = null,
    val stop: PiStopView = PiStopView(),
    val changes: PiGitChanges? = null,
    val history: PiHistory? = null,
    val historyContinuation: PiWorkspaceTarget? = null,
    val modelPicker: PiModelPickerView? = null,
    val settingModel: Boolean = false,
    val terminal: TerminalPane? = null,
) {
    val sessionActionsLocked: Boolean get() = requestingSession || newSessionOutcome?.requiresReopen == true

    val chat: PiPaneRoute.Chat? get() = route as? PiPaneRoute.Chat

    val supportsLiveSend: Boolean get() = chat?.snapshot?.let {
        it.inputEnabled && it.sendEpoch != null && it.sendEpoch != unsupportedSendEpoch
    } == true && draft?.link == DraftLink.LIVE

    val offersSend: Boolean get() = supportsLiveSend && chat?.pause == null

    fun liveWorkspaceTarget(state: WorkspaceState): PiWorkspaceTarget? {
        val chosen = selection ?: return null
        val chat = chat ?: return null
        val instance = chat.instanceId ?: return null
        if (sessionActionsLocked || chat.pause != null || chat.snapshot?.instanceId != instance ||
            !chosen.confirmsCommandRoute(state, instance)) return null
        return PiWorkspaceTarget(chosen.endpoint, chosen.target, chosen.revision, instance)
    }

    fun chatCloseTarget(state: WorkspaceState): ClosePaneTarget? {
        val live = liveWorkspaceTarget(state) ?: return null
        val row = state.readablePane(live.pane) ?: return null
        return state.closePaneTarget(row)?.takeIf { it.instanceId == live.instanceId }
    }

    fun terminalCloseTarget(state: WorkspaceState): ClosePaneTarget? {
        val chosen = selection ?: return null
        if (!chosen.terminal || terminal?.status != TerminalStatus.LIVE || chosen.freshMode(state) != PaneMode.TERMINAL) return null
        val row = state.readablePane(chosen.target) ?: return null
        return state.closePaneTarget(row)
    }

    val chatCloseBusy: Boolean get() = draft?.pending != null || stop.pending || changes?.request == GitChangesRequest.COMMIT

    fun modelSettingsTarget(state: WorkspaceState): PiWorkspaceTarget? =
        liveWorkspaceTarget(state)?.takeIf { chat?.snapshot?.inputEnabled == true }

    fun sendablePiDraft(state: WorkspaceState): PiSendDraft? {
        if (!offersSend || state.needsReconciliation || selection?.matches(state) != true) return null
        val basis = draft?.sendable ?: return null
        val epoch = chat?.snapshot?.sendEpoch ?: return null
        return PiSendDraft(basis, epoch)
    }

    fun newSessionDraft(state: WorkspaceState, busy: Boolean): PiDraftBasis? {
        if (busy || sessionActionsLocked || chat?.pause != null || chat?.snapshot == null ||
            sending || sendNotice == PiSendNotice.HandedToPi || sendNotice is PiSendNotice.Unconfirmed ||
            commands?.view?.let { it.blocksChatSend || it.loading || it.running || it.outcome == PiCommandRun.Uncertain } == true) return null
        return selection?.newSessionDraft(state, draft)
    }

    fun historyDraft(state: WorkspaceState, busy: Boolean): PiDraftBasis? =
        if (stop.pending || changes?.request == GitChangesRequest.COMMIT) null else newSessionDraft(state, busy)
}

internal data class WorkspacePresentation(
    val state: WorkspaceState = WorkspaceState(),
    val busy: Boolean = false,
    val pane: PanePreview = PanePreview(),
)

internal data class WorkspaceNavigation(
    val pane: PaneNavigation? = null,
    val projectBridge: ProjectBridge? = null,
    val savedChats: SavedChatBridge? = null,
    val savedChatsInFolder: SavedChatRequest? = null,
)

internal data class PaneNavigation(
    val key: Any,
    val endpoint: Endpoint,
    val target: PaneTarget,
    val revision: String,
    val instanceId: String?,
    val terminal: Boolean,
    val liveTarget: PiWorkspaceTarget?,
) {
    fun matches(windowId: String, paneId: String): Boolean = target.windowId == windowId && target.paneId == paneId
}

internal data class PiModelPickerView(
    val read: PiModelSettingsResult? = null,
    val changeFailure: PiModelSettingsFailure? = null,
    val changing: Boolean = false,
)

private class PiModelPickerSession(val selection: PaneSelection, val target: PiWorkspaceTarget) {
    @Volatile var view = PiModelPickerView()
}

internal sealed interface PiSendNotice {
    data object HandedToPi : PiSendNotice
    data object SeenInChat : PiSendNotice
    data class Unconfirmed(val attempt: PiSendAttempt) : PiSendNotice
}

internal data class PiConversation(val endpoint: Endpoint, val target: PaneTarget, val instanceId: String)
private data class SeenSend(val conversation: PiConversation, val epoch: String)
private class PendingSend(val attempt: PiSendAttempt, val handoffDeadline: Long?) {
    fun notice(): PiSendNotice = if (handoffDeadline != null && SystemClock.elapsedRealtime() < handoffDeadline) {
        PiSendNotice.HandedToPi
    } else PiSendNotice.Unconfirmed(attempt)
}

/** Main owns draft sync; separate I/O workers keep it independent of conversation reads. */
internal class WorkspaceCoordinator(
    private val transport: HttpSnapshotTransport,
    private val runtime: BridgeRuntime,
    private val retryBridge: () -> Unit,
    private val reportBridge: (WorkspaceState, String?, busy: Boolean, paneBound: Boolean) -> Unit,
) : AgentListActions, ChatActions, TerminalActions, HistoryActions, ChangesActions, SavedChatPort, BridgeRuntime.WorkspaceUpdates {
    private val _presentation = MutableStateFlow(WorkspacePresentation())
    override val presentation: StateFlow<WorkspacePresentation> = _presentation.asStateFlow()
    private val _navigation = MutableStateFlow(WorkspaceNavigation())
    val navigation = _navigation.asStateFlow()
    private val _agentListResult = MutableStateFlow(AgentListResult())
    override val agentListResult = _agentListResult.asStateFlow()
    private var closingPane = false
    private var pickerBridge: PickerBridge? = null
    @Volatile private var selection: PaneSelection? = null
    @Volatile private var preview = PanePreview() // Worker only reads the immutable draft view for New session.
    private var gitChanges: PiGitChanges? = null
    private var history: PiHistory? = null
    // Confirmed by a refreshed Chat. Keep it across foreground epochs until the UI handles it.
    private var historyContinuation: PiWorkspaceTarget? = null
    @Volatile private var modelPicker: PiModelPickerSession? = null
    private var modelMutation: PiModelPickerSession? = null
    // Remember unresolved delivery, not labels, if the user leaves this exact route.
    private val historyOperations = mutableMapOf<PiWorkspaceTarget, String>()
    private val checkingNavigation: Boolean get() = history?.reading == true && history?.operationId != null
    private val inputBusy: Boolean get() = runtime.mutating || checkingNavigation
    private var newSessionRequest: PiNewSessionTransition? = null
    private val stopRequests = PiStopRequests()
    @Volatile private var draftFeed: HttpSnapshotTransport.DraftFeed? = null
    private var draftRetry: Runnable? = null
    private var draftTimeout: Runnable? = null
    private var sendingPane: PaneSelection? = null
    // Memory only. A return to the same chat cannot bypass review by reopening the pane.
    private val pendingSends = mutableMapOf<PiConversation, PendingSend>()
    private var seenSend: SeenSend? = null
    // Keep only one phone composer. Other chats retain an unresolved notice, never their input or catalog.
    private var commandInput: Pair<PiConversation, PiComposerCommands>? = null
    private val uncertainCommands = mutableSetOf<PiConversation>()

    override fun retry() = retryBridge()

    override fun startAgent(shown: WorkspaceState, anchor: WorkspacePane) {
        val connection = runtime.workspaceBridge ?: return
        if (!runtime.foreground || !runtime.wanted || runtime.mutating || shown.startAgentTarget(anchor) == null) return
        val token = runtime.epoch
        val readyAfter = SystemClock.elapsedRealtime() + 500
        runtime.beginMutation() // Set synchronously, before Compose can deliver another tap.
        display(connection.state)
        runtime.worker.execute {
            try {
                // The worker serializes the launch with inventory reads; recheck after any queued read.
                if (token == runtime.epoch) {
                    connection.startAgent(shown, anchor) { endpoint, target ->
                        if (token == runtime.epoch) transport.startAgent(endpoint, target) else ChangeOutcome.NOT_CONNECTED
                    }
                    runtime.refresh(token)
                }
            } finally {
                runtime.main.postDelayed({
                    runtime.endMutation()
                    if (runtime.foreground) display(connection.state)
                }, (readyAfter - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            }
        }
    }

    override fun closePane(target: ClosePaneTarget) = closePane(target, chosen = null)

    override fun closePane(target: ClosePaneTarget, chosen: PaneSelection?) {
        val connection = runtime.workspaceBridge ?: return
        if (!runtime.foreground || !runtime.wanted || inputBusy || target.impact == ClosePaneImpact.FINAL_PANE) return
        if (chosen != null && (selection !== chosen || chosen.sync.view.pending != null ||
            stopRequests.view(chosen, connection.state, preview.chat, sessionActionsLocked(chosen)).pending ||
            gitChanges?.request == GitChangesRequest.COMMIT)) return
        val token = runtime.epoch
        runtime.beginMutation() // Reserve the mutation before queuing it behind an inventory read.
        closingPane = true
        display(connection.state)
        runtime.worker.execute {
            try {
                if (token == runtime.epoch) {
                    connection.closePane(target) {
                        when {
                            token != runtime.epoch -> ChangeOutcome.NOT_CONNECTED
                            chosen != null && !matchesCloseSelection(chosen, connection.state, target) ->
                                ChangeOutcome.TARGET_UNAVAILABLE
                            else -> transport.closePane(target)
                        }
                    }
                    // Read only. An unconfirmed close must never be resent during reconciliation.
                    runtime.refresh(token)
                }
            } finally {
                runtime.main.post {
                    closingPane = false
                    runtime.endMutation()
                    if (runtime.foreground) display(connection.state)
                }
            }
        }
    }

    private fun matchesCloseSelection(chosen: PaneSelection, state: WorkspaceState, target: ClosePaneTarget): Boolean {
        if (selection !== chosen) return false
        return if (chosen.terminal) {
            // A queued read can detect Pi before the terminal UI receives the update.
            chosen.terminalRead is TerminalRead.Output && preview.terminalCloseTarget(state) == target
        } else {
            preview.chatCloseTarget(state) == target
        }
    }

    private fun projectPickerBridge(shown: WorkspaceState): ProjectBridge? {
        val target = ProjectTarget.from(shown)
        val bridge = target?.let {
            pickerBridge?.takeIf { it.target == target && it.token == runtime.epoch } ?: PickerBridge(target, runtime.epoch)
        }
        pickerBridge = bridge
        return bridge?.takeIf { it.target.isAvailable(shown) }
    }

    private inner class PickerBridge(val target: ProjectTarget, val token: Long) : ProjectBridge {
        private fun canUse(state: WorkspaceState): Boolean =
            runtime.foreground && runtime.wanted && token == runtime.epoch && pickerBridge === this && target.isAvailable(state)

        override suspend fun listFolders(folder: String): List<ProjectFolder> {
            val connection = checkNotNull(runtime.workspaceBridge)
            check(canUse(connection.state))
            val folders = transport.listProjectFolders(target.endpoint, folder)
            check(canUse(connection.state))
            return folders
        }

        override suspend fun launch(folder: String): ProjectLaunch = suspendCancellableCoroutine { result ->
            val connection = runtime.workspaceBridge
            if (connection == null || !canUse(connection.state) || inputBusy || !result.isActive) {
                result.resume(ProjectLaunch.REJECTED)
                return@suspendCancellableCoroutine
            }
            runtime.beginMutation() // Reserve the mutation before queuing it behind any in-flight snapshot read.
            display(connection.state)
            runtime.worker.execute {
                // Don't dispatch a queued tap after invalidation. Once sent, finish reconciliation
                // even if the dialog's coroutine is cancelled.
                var outcome = ChangeOutcome.UNCERTAIN
                try {
                    outcome = if (token == runtime.epoch && result.isActive) connection.openProject(target) {
                        if (token == runtime.epoch && result.isActive) transport.openProject(target.endpoint, target.session, folder)
                        else ChangeOutcome.NOT_CONNECTED
                    } else ChangeOutcome.NOT_CONNECTED
                } catch (failure: Exception) {
                    Log.w("Glowkin", "Open project failed: ${failure.javaClass.simpleName}")
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                } finally {
                    runtime.main.post {
                        runtime.endMutation()
                        if (runtime.foreground) display(connection.state)
                        result.resume(when (outcome) {
                            ChangeOutcome.APPLIED -> ProjectLaunch.ACCEPTED
                            ChangeOutcome.UNCERTAIN -> ProjectLaunch.UNCERTAIN
                            else -> ProjectLaunch.REJECTED
                        })
                    }
                }
                if (outcome == ChangeOutcome.APPLIED || outcome == ChangeOutcome.UNCERTAIN) runtime.refresh(token)
            }
        }
    }

    private fun savedChatSource(state: WorkspaceState): PiWorkspaceTarget? =
        preview.liveWorkspaceTarget(state)?.takeIf {
            preview.chat?.snapshot?.inputEnabled == true
        }

    private fun matchesSavedChatRequest(request: SavedChatRequest, state: WorkspaceState): Boolean =
        SavedChatBridge.from(state) == request.bridge &&
            (request.source?.let { it == savedChatSource(state) } ?: (selection == null))

    override suspend fun listSavedChats(request: SavedChatRequest): SavedChatList = savedChatWork(
        unavailable = SavedChatList.Failed(SavedChatFailure.UNAVAILABLE),
    ) { state ->
        if (matchesSavedChatRequest(request, state)) transport.listSavedChats(request)
        else SavedChatList.Failed(SavedChatFailure.CONFLICT)
    }

    override suspend fun resumeSavedChat(request: SavedChatRequest, key: String, operationId: String): SavedChatOutcome {
        val blocked = SavedChatOutcome.Rejected(SavedChatFailure.BLOCKED)
        val state = runtime.workspaceBridge?.state ?: return blocked
        if (inputBusy || !matchesSavedChatRequest(request, state)) return blocked
        val chosen = selection
        // The worker rechecks the exact empty draft basis immediately before submitting.
        val draft = if (request.source != null) preview.historyDraft(state, busy = false) ?: return blocked else null
        if (preview.settingModel || chosen?.let { stopRequests.view(it, state, preview.chat, locked = false).pending } == true) return blocked
        return savedChatWork(unavailable = blocked, mutating = true) { latest ->
            if (!matchesSavedChatRequest(request, latest) || selection !== chosen ||
                (chosen != null && chosen.newSessionDraft(latest, preview.draft) != draft)) blocked
            else transport.resumeSavedChat(request, key, operationId)
        }
    }

    override suspend fun checkSavedChat(bridge: SavedChatBridge, operationId: String): SavedChatOutcome = savedChatWork(
        unavailable = SavedChatOutcome.Rejected(SavedChatFailure.UNAVAILABLE),
    ) { state ->
        if (SavedChatBridge.from(state) != bridge) SavedChatOutcome.Rejected(SavedChatFailure.UNAVAILABLE)
        else transport.checkSavedChat(bridge, operationId)
    }

    private suspend fun <T> savedChatWork(
        unavailable: T,
        mutating: Boolean = false,
        action: (WorkspaceState) -> T,
    ): T = suspendCancellableCoroutine { result ->
        val connection = runtime.workspaceBridge
        if (connection == null || !runtime.foreground || !runtime.wanted || inputBusy) {
            result.resume(unavailable)
            return@suspendCancellableCoroutine
        }
        val token = runtime.epoch
        if (mutating) {
            runtime.beginMutation()
            display(connection.state)
        }
        runtime.worker.execute {
            var outcome = unavailable
            try {
                runtime.readWhenIdle {
                    if (token == runtime.epoch && result.isActive) outcome = action(connection.state)
                }
                // A verified pane can be new to the inventory. Reconcile before attempting attachment.
                if (outcome is SavedChatOutcome.Verified) runtime.refresh(token)
            } finally {
                runtime.main.post {
                    if (mutating) {
                        runtime.endMutation()
                        if (runtime.foreground) display(connection.state)
                    }
                    if (result.isActive) result.resume(outcome)
                }
            }
        }
    }

    fun openVerifiedSavedChat(request: SavedChatRequest, target: PiWorkspaceTarget): Boolean {
        val current = runtime.workspaceBridge?.state ?: return false
        if (!runtime.foreground || !runtime.wanted || inputBusy || !request.bridge.canAttach(target, current)) return false
        val chosen = selection
        val source = request.source
        if (source == null) {
            if (chosen != null) return false
        } else {
            if (chosen == null || chosen.endpoint != source.endpoint || chosen.target != source.pane ||
                chosen.revision != source.bridgeRevision || !chosen.sync.view.editorText.isNullOrEmpty() ||
                chosen.sync.view.pending != null || !preview.commands?.view?.text.isNullOrEmpty()) return false
        }
        // Never reuse the source composer or draft sync, even if Pi reports the same instance.
        return openPane(current, PaneSelection(target.endpoint, target.pane, target.bridgeRevision,
            route = PiPaneRoute.Chat(instanceId = target.instanceId)), resetComposer = true)
    }

    override fun selectPane(shown: WorkspaceState, target: PaneTarget): Boolean {
        if (newSessionRequest != null) return false
        val current = runtime.workspaceBridge?.state ?: return false
        val chosen = PaneSelection.forOpen(shown, current, target) ?: return false
        return openPane(shown, chosen)
    }

    private fun openPane(shown: WorkspaceState, chosen: PaneSelection, resetComposer: Boolean = false): Boolean {
        val current = runtime.workspaceBridge?.state ?: return false
        if (!runtime.foreground || !runtime.wanted || !chosen.matches(shown) || !chosen.matches(current)) return false
        val token = runtime.epoch
        preview.commands?.invalidateRoute()
        stopDraftFeed()
        if (resetComposer || chosen.reopenRead) {
            // A replacement may find the same instance. Do not retain its phone composer or Send feedback.
            fun isSamePane(it: PiConversation) = it.endpoint == chosen.endpoint && it.target == chosen.target
            if (commandInput?.first?.let(::isSamePane) == true) commandInput = null
            if (seenSend?.conversation?.let(::isSamePane) == true) seenSend = null
            if (chosen.reopenRead) chosen.sessionChange.reopenStatus = PiChatReopen.READING
        }
        gitChanges = null
        history = null
        historyContinuation = null
        modelPicker = null
        selection = chosen
        preview = if (chosen.terminal) PanePreview(selection = chosen, terminal = TerminalPane())
        else PanePreview(chosen, chosen.route)
        updatePresentation(shown)
        runtime.worker.execute {
            runtime.readWhenIdle {
                val state = runtime.workspaceBridge!!.state
                if (chosen.terminal) {
                    if (chosen.terminalRead == null) readTerminal(token, state, chosen)
                } else if (!chosen.readStarted) readPreview(token, state, chosen, explicitReopen = chosen.reopenRead)
            }
            if (chosen.reopenRead) runtime.main.post {
                if (chosen.sessionChange.reopenStatus == PiChatReopen.READING) {
                    chosen.sessionChange.reopenStatus = PiChatReopen.FAILED
                }
                if (token == runtime.epoch && selection === chosen && runtime.foreground) display(runtime.workspaceBridge!!.state)
            }
        }
        return true
    }

    fun clearPane() {
        resetPane()
        val current = _presentation.value
        updatePresentation(current.state, _agentListResult.value.actionError)
    }

    private fun resetPane() {
        preview.commands?.invalidateRoute()
        stopDraftFeed()
        gitChanges = null
        history = null
        historyContinuation = null
        modelPicker = null
        selection = null
        preview = PanePreview()
    }

    private fun stopDraftFeed() {
        draftRetry?.let(runtime.main::removeCallbacks)
        draftRetry = null
        draftTimeout?.let(runtime.main::removeCallbacks)
        draftTimeout = null
        val feed = draftFeed
        draftFeed = null
        feed?.close()
    }

    private fun startDraftFeed(chosen: PaneSelection, instance: String) {
        if (draftFeed != null || draftRetry != null || chosen.sync.view.link == DraftLink.UNSUPPORTED) return
        val source = chosen.sync.open(instance) ?: return
        val feed = transport.openDraftFeed(chosen.endpoint, chosen.target, chosen.revision, instance)
        draftFeed = feed
        runtime.feedWorker.execute {
            val unsupported = try {
                feed.read { frame ->
                    // Bound queued delivery without dropping the matching echo of an applied mutation.
                    val delivery = FutureTask {
                        if (selection === chosen && draftFeed === feed) {
                            chosen.sync.receive(source, frame)
                            display(runtime.workspaceBridge!!.state)
                            dispatchDraft(chosen)
                        }
                    }
                    runtime.main.post(delivery)
                    delivery.get()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@execute
            }
            runtime.main.post {
                if (selection === chosen && draftFeed === feed) loseDraftFeed(chosen, unsupported)
            }
        }
    }

    private fun loseDraftFeed(chosen: PaneSelection, unsupported: Boolean = false) {
        stopDraftFeed()
        chosen.sync.disconnect(unsupported)
        if (!unsupported) {
            val retry = Runnable {
                draftRetry = null
                if (selection === chosen) display(runtime.workspaceBridge!!.state)
            }
            draftRetry = retry
            runtime.main.postDelayed(retry, 500)
        }
        display(runtime.workspaceBridge!!.state)
    }

    override fun editPiDraft(chosen: PaneSelection, before: String, text: String) {
        val state = runtime.workspaceBridge?.state ?: return
        if (!runtime.foreground || !runtime.wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen)) return
        if (!chosen.matches(state)) display(state)
        chosen.sync.edit(before, text)
        preview = preview.copy(sendFeedback = null)
        display(state)
        dispatchDraft(chosen)
    }

    override fun discardDraftRecovery(chosen: PaneSelection) {
        if (selection !== chosen || sessionActionsLocked(chosen)) return
        chosen.sync.discardRecovery()
        display(runtime.workspaceBridge!!.state)
    }

    override fun applyDraftRecovery(chosen: PaneSelection, basis: PiDraftBasis, phoneText: String) {
        val state = runtime.workspaceBridge?.state ?: return
        if (!runtime.foreground || !runtime.wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen) ||
            !chosen.confirmsCommandRoute(state, basis.instanceId) || draftFeed == null) return
        if (!chosen.sync.applyRecovery(basis, phoneText)) return
        display(state)
        dispatchDraft(chosen)
    }

    private fun dispatchDraft(chosen: PaneSelection) {
        val feed = draftFeed ?: return
        if (selection !== chosen || inputBusy || sessionActionsLocked(chosen) || !chosen.matches(runtime.workspaceBridge!!.state)) return
        val edit = chosen.sync.begin(SystemClock.elapsedRealtime()) ?: return
        draftTimeout?.let(runtime.main::removeCallbacks)
        val timeout = Runnable {
            if (selection === chosen && draftFeed === feed) {
                chosen.sync.expire(edit, SystemClock.elapsedRealtime())
                if (chosen.sync.view.link == DraftLink.DISCONNECTED) loseDraftFeed(chosen)
            }
        }
        draftTimeout = timeout
        runtime.main.postDelayed(timeout, 4_000)
        val token = runtime.epoch
        runtime.editWorker.execute {
            val revision = if (token == runtime.epoch && selection === chosen && draftFeed === feed && chosen.matches(runtime.workspaceBridge!!.state)) {
                transport.editLiveDraft(chosen.endpoint, chosen.target, chosen.revision, edit)
            } else null
            runtime.main.post {
                if (selection !== chosen || draftFeed !== feed) return@post
                chosen.sync.acknowledge(edit, revision)
                if (chosen.sync.view.link == DraftLink.DISCONNECTED) loseDraftFeed(chosen)
                else {
                    display(runtime.workspaceBridge!!.state)
                    dispatchDraft(chosen)
                }
            }
        }
    }

    /** Returns whether the request started, not whether Pi received the draft. */
    override fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt?): Boolean {
        val state = runtime.workspaceBridge?.state ?: return false
        val endpoint = state.endpoint ?: return false
        val conversation = PiConversation(endpoint, chosen.target, shown.basis.instanceId)
        val feed = draftFeed ?: return false
        if (!runtime.foreground || !runtime.wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.sendablePiDraft(state) != shown) return false
        when (val notice = pendingSends[conversation]?.notice()) {
            PiSendNotice.HandedToPi -> return false
            is PiSendNotice.Unconfirmed -> if (notice.attempt !== reviewed || reviewed.text != shown.basis.text) return false
            else -> if (reviewed != null) return false
        }
        if (!runtime.reserveNetwork()) {
            preview = preview.copy(sendFeedback = "Bridge is busy. Try again.")
            display(state)
            return false
        }
        val token = runtime.epoch
        runtime.beginMutation()
        sendingPane = chosen
        preview = preview.copy(sendFeedback = null)
        display(state)
        runtime.worker.execute {
            fun canStillSend(): Boolean {
                val latest = runtime.workspaceBridge!!.state
                return token == runtime.epoch && selection === chosen && draftFeed === feed && chosen.matches(latest) &&
                    !latest.needsReconciliation
            }
            var attempt: PiSendAttempt? = null
            var outcome: PiSendOutcome? = null
            var feedback = "Send not attempted. Review the current PC draft and try again."
            try {
                val route = chosen.route as? PiPaneRoute.Chat
                if (canStillSend() && route?.instanceId == shown.basis.instanceId) {
                    val read = transport.readPiChat(endpoint, chosen.target, shown.basis.instanceId)
                    if (read == PiChatRead.Exited && canStillSend()) {
                        applyChatRead(token, runtime.workspaceBridge!!.state, chosen, route, read)
                    }
                    val fresh = (read as? PiChatRead.Available)?.snapshot
                    attempt = fresh?.prepareSend(shown)
                    feedback = when {
                        fresh?.inputEnabled == false -> "Send not attempted. The bridge is read-only."
                        fresh != null && fresh.sendEpoch == null -> "Phone Send unavailable. Send on PC."
                        fresh != null && (fresh.activity != PiActivity.IDLE || fresh.queued) -> "Send not attempted. Pi is not idle."
                        read == PiChatRead.Unavailable -> "Send not attempted. Could not verify the PC draft."
                        else -> feedback
                    }
                    if (attempt != null && canStillSend()) {
                        outcome = transport.sendPiDraft(endpoint, chosen.target, chosen.revision, shown)
                    }
                }
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                sendingPane = null
                runtime.endMutation()
                when (outcome) {
                    PiSendOutcome.HANDED_TO_PI, PiSendOutcome.UNCERTAIN -> {
                        // Give local Pi preflight a short observation window. Silence never proves failure.
                        val deadline = if (outcome == PiSendOutcome.HANDED_TO_PI) SystemClock.elapsedRealtime() + 6_000 else null
                        pendingSends[conversation] = PendingSend(checkNotNull(attempt), deadline)
                        if (seenSend?.conversation == conversation) seenSend = null
                    }
                    else -> Unit
                }
                if (token == runtime.epoch && selection === chosen) {
                    preview = preview.copy(
                        sendFeedback = when (outcome) {
                            PiSendOutcome.HANDED_TO_PI, PiSendOutcome.UNCERTAIN -> null
                            PiSendOutcome.INPUT_DISABLED -> "Send rejected. The bridge is read-only."
                            PiSendOutcome.REJECTED -> "Send rejected. Review the current Pi chat and draft."
                            PiSendOutcome.UNSUPPORTED -> "Phone Send unavailable. Send on PC."
                            null -> feedback
                        },
                        unsupportedSendEpoch = shown.epoch.takeIf { outcome == PiSendOutcome.UNSUPPORTED },
                    )
                }
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
                if (token == runtime.epoch && selection === chosen) runtime.worker.execute { runtime.refresh(token) }
            }
        }
        return true
    }

    override fun refreshGitChanges(target: PiWorkspaceTarget) {
        val chosen = liveChangesRoute(target) ?: return
        val current = gitChanges ?: PiGitChanges(target)
        if (current.target != target || current.request != null) return
        val pending = current.refreshing()
        runGitChangesRequest(chosen, pending) { canDispatch ->
            var read: GitChangesRead = GitChangesRead.Failed(GitChangesFailure.UNAVAILABLE)
            runtime.readWhenIdle { if (canDispatch()) read = transport.readGitChanges(target) }
            pending.afterRefresh(read)
        }
    }

    override fun selectGitPaths(target: PiWorkspaceTarget, shown: GitChangesSnapshot, paths: Set<String>) {
        if (liveChangesRoute(target) == null) return
        val current = gitChanges?.takeIf { it.target == target } ?: return
        gitChanges = current.select(shown, paths)
        display(runtime.workspaceBridge!!.state)
    }

    override fun editGitMessage(target: PiWorkspaceTarget, message: String) {
        val current = gitChanges?.takeIf { it.target == target && it.request == null } ?: return
        if (liveChangesRoute(target) == null) return
        gitChanges = current.copy(message = message)
        display(runtime.workspaceBridge!!.state)
    }

    override fun commitGitChanges(target: PiWorkspaceTarget, shown: GitChangesSnapshot) {
        if (closingPane) return
        val chosen = liveChangesRoute(target) ?: return
        val commit = gitChanges?.takeIf { it.target == target }?.commit(shown) ?: return
        val pending = gitChanges!!.committing()
        runGitChangesRequest(chosen, pending) { canDispatch ->
            var failure: GitChangesFailure? = GitChangesFailure.STALE
            runtime.readWhenIdle { if (canDispatch()) failure = transport.commitGitChanges(target, commit) }
            pending.afterCommit(failure)
        }
    }

    private fun liveChangesRoute(target: PiWorkspaceTarget): PaneSelection? {
        val current = runtime.workspaceBridge?.state ?: return null
        val chosen = selection ?: return null
        if (!runtime.foreground || !runtime.wanted || sessionActionsLocked(chosen) || preview.liveWorkspaceTarget(current) != target) return null
        return chosen
    }

    private fun runGitChangesRequest(
        chosen: PaneSelection,
        pending: PiGitChanges,
        execute: (() -> Boolean) -> PiGitChanges,
    ) {
        val token = runtime.epoch
        val target = pending.target
        gitChanges = pending
        display(runtime.workspaceBridge!!.state)
        runtime.worker.execute {
            val result = execute {
                token == runtime.epoch && selection === chosen && chosen.confirmsCommandRoute(runtime.workspaceBridge!!.state, target.instanceId)
            }
            runtime.main.post {
                if (gitChanges !== pending) return@post
                gitChanges = result
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
                if (result.committed && pending.request == GitChangesRequest.COMMIT) refreshGitChanges(target)
            }
        }
    }

    override fun openPiModelPicker(chosen: PaneSelection) {
        val state = runtime.workspaceBridge?.state ?: return
        if (!runtime.foreground || !runtime.wanted || selection !== chosen || sessionActionsLocked(chosen) || modelPicker != null) return
        val target = preview.modelSettingsTarget(state) ?: return
        val picker = PiModelPickerSession(chosen, target)
        modelPicker = picker
        display(state)
        val token = runtime.epoch
        runtime.worker.execute { runtime.readWhenIdle { readModelPicker(token, picker) } }
    }

    override fun closePiModelPicker(chosen: PaneSelection) {
        if (modelPicker?.selection !== chosen) return
        modelPicker = null
        if (runtime.foreground) display(runtime.workspaceBridge!!.state)
    }

    override fun choosePiModelSetting(chosen: PaneSelection, revision: String, choice: PiModelChoice) {
        val state = runtime.workspaceBridge?.state ?: return
        val picker = modelPicker?.takeIf { it.selection === chosen } ?: return
        val view = picker.view
        val settings = (view.read as? PiModelSettingsResult.Available)?.settings ?: return
        val conversation = PiConversation(picker.target.endpoint, picker.target.pane, picker.target.instanceId)
        if (!runtime.foreground || !runtime.wanted || view.changing || inputBusy || sessionActionsLocked(chosen) ||
            !isLiveModelPicker(runtime.epoch, picker) || preview.modelSettingsTarget(state) != picker.target ||
            preview.chat?.snapshot?.canChangeModelSettings != true || chosen.sync.view.pending != null ||
            stopRequests.view(chosen, state, preview.chat, locked = false).pending ||
            pendingSends[conversation]?.notice() == PiSendNotice.HandedToPi ||
            settings.revision != revision || !settings.offers(choice)) return
        if (!runtime.reserveNetwork()) {
            picker.view = view.copy(changeFailure = PiModelSettingsFailure.BRIDGE_BUSY)
            display(state)
            return
        }
        val token = runtime.epoch
        modelMutation = picker
        runtime.beginMutation()
        picker.view = view.copy(changing = true, changeFailure = null)
        display(state)
        runtime.worker.execute {
            val result: PiModelSettingsResult
            val fresh: PiModelSettingsResult?
            try {
                val chat = chosen.route as? PiPaneRoute.Chat
                result = if (isLiveModelPicker(token, picker) && chat?.snapshot?.canChangeModelSettings == true) {
                    transport.setPiModelSettings(picker.target, revision, choice)
                } else PiModelSettingsResult.Failed(PiModelSettingsFailure.CONFLICT)
                // A failed or missing reply does not authorize another write. Only read the current settings.
                fresh = when {
                    result is PiModelSettingsResult.Available -> result
                    isLiveModelPicker(token, picker) -> transport.readPiModelSettings(picker.target)
                    else -> null
                }
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                modelMutation = null
                runtime.endMutation()
                if (token == runtime.epoch && modelPicker === picker) {
                    picker.view = PiModelPickerView(fresh, (result as? PiModelSettingsResult.Failed)?.failure)
                }
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
            }
        }
    }

    private fun isLiveModelPicker(token: Long, picker: PiModelPickerSession): Boolean {
        val chosen = picker.selection
        return token == runtime.epoch && modelPicker === picker && selection === chosen &&
            chosen.confirmsCommandRoute(runtime.workspaceBridge!!.state, picker.target.instanceId) &&
            (chosen.route as? PiPaneRoute.Chat)?.snapshot?.inputEnabled == true
    }

    // Called with the network lease, on open and as part of the existing foreground poll.
    private fun readModelPicker(token: Long, picker: PiModelPickerSession) {
        val view = picker.view
        val failure = (view.read as? PiModelSettingsResult.Failed)?.failure
        if (view.changing || failure == PiModelSettingsFailure.UNSUPPORTED || failure == PiModelSettingsFailure.EXITED ||
            !isLiveModelPicker(token, picker)) return
        val result = transport.readPiModelSettings(picker.target)
        runtime.main.post {
            if (isLiveModelPicker(token, picker) && picker.view === view) {
                picker.view = view.copy(read = result)
                display(runtime.workspaceBridge!!.state)
            }
        }
    }

    override fun refreshPiHistory(chosen: PaneSelection, target: PiWorkspaceTarget, checkAgain: Boolean) {
        val state = runtime.workspaceBridge?.state ?: return
        if (!isLiveHistoryRoute(chosen, target, state)) return
        if (history?.reading == true) return
        val operation = historyOperations[target]
        if (operation != null && !checkAgain) {
            // A new selection cannot automatically act on a previous selection's delivery.
            if (history == null) {
                history = PiHistory(operationId = operation, notice = PiHistoryNotice.UNCERTAIN)
                display(state)
            }
            return
        }
        val pending = PiHistory(operationId = operation, reading = true)
        history = pending
        display(state)
        checkPiHistory(runtime.epoch, chosen, target, pending, reviewed = checkAgain)
    }

    override fun navigatePiHistory(
        chosen: PaneSelection,
        target: PiWorkspaceTarget,
        shown: PiHistorySnapshot,
        nodeId: String,
        summarize: Boolean,
    ) {
        val state = runtime.workspaceBridge?.state ?: return
        if (!isLiveHistoryRoute(chosen, target, state)) return
        val conversation = PiConversation(target.endpoint, target.pane, target.instanceId)
        val feed = draftFeed ?: return
        val draft = preview.historyDraft(state, inputBusy)?.takeIf {
            !stopRequests.view(chosen, state, preview.chat, locked = false).pending &&
                gitChanges?.request != GitChangesRequest.COMMIT && conversation !in pendingSends
        } ?: return
        if (target in historyOperations) return
        val move = history?.move(shown, nodeId, summarize, UUID.randomUUID().toString().replace("-", "")) ?: return
        if (!runtime.reserveNetwork()) {
            history = history?.copy(notice = PiHistoryNotice.BUSY)
            display(state)
            return
        }
        val token = runtime.epoch
        val pending = PiHistory(snapshot = shown, operationId = move.operationId, reading = true)
        history = pending
        historyOperations[target] = move.operationId
        runtime.beginMutation()
        display(state)
        runtime.worker.execute {
            val rejected = try {
                if (token == runtime.epoch && selection === chosen && draftFeed === feed &&
                    chosen.newSessionDraft(runtime.workspaceBridge!!.state, preview.draft) == draft) {
                    transport.navigatePiHistory(target, move)
                } else PiHistoryNotice.CONFLICT
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                runtime.endMutation()
                val shouldCheck = rejected == null || rejected == PiHistoryNotice.UNCERTAIN
                if (!shouldCheck) historyOperations.remove(target)
                if (token == runtime.epoch && selection === chosen && history === pending) {
                    if (shouldCheck) {
                        checkPiHistory(token, chosen, target, pending,
                            polling = PiHistoryPolling(SystemClock.elapsedRealtime() + 75_000))
                    } else history = PiHistory(notice = rejected)
                }
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
            }
        }
    }

    override fun acknowledgeHistoryContinuation(chosen: PaneSelection, target: PiWorkspaceTarget) {
        if (selection !== chosen || historyContinuation != target || preview.chat?.instanceId != target.instanceId) return
        historyContinuation = null
        updatePresentation(presentation.value.state, _agentListResult.value.actionError)
    }

    private fun isLiveHistoryRoute(chosen: PaneSelection, target: PiWorkspaceTarget, state: WorkspaceState): Boolean =
        runtime.foreground && runtime.wanted && selection === chosen && !sessionActionsLocked(chosen) && preview.liveWorkspaceTarget(state) == target

    private fun checkPiHistory(
        token: Long,
        chosen: PaneSelection,
        target: PiWorkspaceTarget,
        pending: PiHistory,
        polling: PiHistoryPolling? = null,
        reviewed: Boolean = false,
        delay: Long = 0,
    ) {
        runtime.worker.schedule({
            // Even polling is bound to the displayed selection, bridge, pane, and Pi instance.
            fun current() = token == runtime.epoch && selection === chosen
            fun live() = current() && chosen.confirmsCommandRoute(runtime.workspaceBridge!!.state, target.instanceId)
            if (!current()) return@schedule
            var read: PiHistoryRead = PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE)
            runtime.readWhenIdle { if (live()) read = transport.listPiHistory(target) }
            val nextPoll = polling?.after(read, pending.operationId, SystemClock.elapsedRealtime())
            val result = pending.afterRead(read, moreChecks = nextPoll != null, reviewed = reviewed)
            var refreshed: PiChatSnapshot? = null
            if (result.notice == PiHistoryNotice.SUCCEEDED) {
                runtime.readWhenIdle {
                    if (live()) {
                        val chat = readPreview(token, runtime.workspaceBridge!!.state, chosen) as? PiChatRead.Available
                        refreshed = chat?.snapshot?.takeIf { it.instanceId == target.instanceId }
                    }
                }
            }
            runtime.main.post {
                if (!current() || !runtime.foreground || history !== pending) return@post
                val state = runtime.workspaceBridge!!.state
                val next = when {
                    chosen.route == PiPaneRoute.Exited || result.notice == PiHistoryNotice.EXITED ->
                        PiHistory(notice = PiHistoryNotice.EXITED)
                    result.notice == PiHistoryNotice.SUCCEEDED &&
                        (refreshed == null || preview.chat?.snapshot !== refreshed || !live()) ->
                        PiHistory(operationId = pending.operationId, notice = PiHistoryNotice.CHAT_UNAVAILABLE)
                    !live() -> PiHistory(operationId = pending.operationId, notice = if (pending.operationId == null)
                        PiHistoryNotice.UNAVAILABLE else PiHistoryNotice.UNCERTAIN)
                    else -> result
                }
                history = next
                if (next.notice == PiHistoryNotice.SUCCEEDED) historyContinuation = target
                if (next.operationId == null) historyOperations.remove(target)
                display(state)
                if (next.reading && nextPoll != null) checkPiHistory(token, chosen, target, next, polling = nextPoll, delay = 1_500)
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    override fun stopPiRun(chosen: PaneSelection, shown: PiStopRun) {
        val connection = runtime.workspaceBridge ?: return
        if (!runtime.foreground || !runtime.wanted || closingPane || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.chat?.stoppableRun != shown) return
        val request = stopRequests.begin(chosen, connection.state, shown) ?: return
        val token = runtime.epoch
        display(connection.state)
        // Stop is bound to the displayed run, not to Send's HTTP response or tracking state.
        runtime.stopWorker.execute {
            val outcome = if (token == runtime.epoch && request.canDispatch(selection, connection.state)) {
                transport.stopPiRun(chosen.endpoint, chosen.target, chosen.revision, request.run)
            } else PiStopOutcome.STALE
            runtime.main.post {
                stopRequests.finish(request, outcome)
                if (runtime.foreground) display(connection.state)
                if (token == runtime.epoch && selection === chosen) runtime.worker.execute { runtime.refresh(token) }
            }
        }
    }

    private fun sessionActionsLocked(chosen: PaneSelection): Boolean =
        newSessionRequest === chosen.sessionChange || chosen.sessionChange.outcome?.requiresReopen == true

    /** Returns whether the request started, not whether Pi switched sessions. */
    override fun newPiSession(chosen: PaneSelection, shown: PiDraftBasis): Boolean {
        val state = runtime.workspaceBridge?.state ?: return false
        val feed = draftFeed ?: return false
        val conversation = PiConversation(chosen.endpoint, chosen.target, shown.instanceId)
        if (!runtime.foreground || !runtime.wanted || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.newSessionDraft(state, inputBusy) != shown || conversation in pendingSends) return false
        val change = chosen.sessionChange
        if (!runtime.reserveNetwork()) {
            change.outcome = PiNewSessionOutcome.BLOCKED
            display(state)
            return false
        }
        val token = runtime.epoch
        newSessionRequest = change
        change.outcome = null
        runtime.beginMutation()
        display(state)
        runtime.worker.execute {
            val outcome = try {
                if (token == runtime.epoch && selection === chosen && draftFeed === feed &&
                    chosen.newSessionDraft(runtime.workspaceBridge!!.state, preview.draft) == shown) {
                    transport.newPiSession(chosen.endpoint, chosen.target, chosen.revision, shown.instanceId)
                } else PiNewSessionOutcome.BLOCKED
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                // Keep the result even if the old instance disappeared or the Activity stopped.
                change.outcome = outcome
                newSessionRequest = null
                runtime.endMutation()
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
                if (token == runtime.epoch && selection === chosen) runtime.worker.execute { runtime.refresh(token) }
            }
        }
        return true
    }

    override fun reopenPiChat(chosen: PaneSelection): Boolean {
        val state = runtime.workspaceBridge?.state ?: return false
        if (!runtime.foreground || !runtime.wanted || selection !== chosen || runtime.mutating ||
            chosen.sessionChange.reopenStatus == PiChatReopen.READING) return false
        val fresh = chosen.freshChatForReopen(state) ?: return false
        return openPane(state, fresh)
    }

    private fun commandRoute(conversation: PiConversation): PaneSelection? {
        val chosen = selection ?: return null
        if (!runtime.foreground || !runtime.wanted || sessionActionsLocked(chosen) || !isCommandRoute(chosen, conversation)) return null
        return chosen
    }

    private fun isCommandRoute(chosen: PaneSelection, conversation: PiConversation): Boolean {
        val state = runtime.workspaceBridge?.state ?: return false
        return selection === chosen && chosen.endpoint == conversation.endpoint && chosen.target == conversation.target &&
            chosen.confirmsCommandRoute(state, conversation.instanceId)
    }

    private fun listPiCommands(conversation: PiConversation, commands: PiComposerCommands, request: PiCommandComposer.Discovery) {
        if (commandInput?.second !== commands) return
        val chosen = commandRoute(conversation)
        if (chosen == null) {
            commands.listed(request, PiCommandList.Failed(PiCommandFailure.UNAVAILABLE))
            return
        }
        val token = runtime.epoch
        runtime.worker.execute {
            // Queue behind a poll, then recheck the same instance and route before sending.
            var result: PiCommandList = PiCommandList.Failed(PiCommandFailure.BUSY)
            runtime.readWhenIdle {
                if (token == runtime.epoch && isCommandRoute(chosen, conversation)) {
                    result = transport.listPiCommands(chosen.endpoint, chosen.target, chosen.revision, conversation.instanceId)
                }
            }
            runtime.main.post {
                if (token == runtime.epoch && selection === chosen) {
                    commands.listed(request, if (isCommandRoute(chosen, conversation)) result
                        else PiCommandList.Failed(PiCommandFailure.STALE))
                }
            }
        }
    }

    private fun runPiCommand(conversation: PiConversation, commands: PiComposerCommands): Boolean {
        if (commandInput?.second !== commands || inputBusy || !commands.view.canRun ||
            selection?.let(::sessionActionsLocked) == true) return false
        val attempt = commands.begin() ?: return false
        val chosen = commandRoute(conversation)
        if (chosen == null || chosen.sync.view.pending != null || !runtime.reserveNetwork()) {
            commands.finished(attempt, PiCommandRun.Rejected(
                if (chosen == null) PiCommandFailure.STALE else PiCommandFailure.BUSY))
            return false
        }
        val token = runtime.epoch
        runtime.beginMutation()
        display(runtime.workspaceBridge!!.state)
        runtime.worker.execute {
            val result = try {
                if (token == runtime.epoch && isCommandRoute(chosen, conversation)) {
                    transport.runPiCommand(chosen.endpoint, chosen.target, chosen.revision, conversation.instanceId, attempt)
                } else PiCommandRun.Rejected(PiCommandFailure.STALE)
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                // Record delivery even if the screen closed or the foreground epoch changed.
                commands.finished(attempt, result)
                if (result == PiCommandRun.Uncertain) {
                    uncertainCommands.add(conversation)
                    commandInput?.takeIf { it.first == conversation && it.second !== commands }
                        ?.second?.restoreUncertainty()
                }
                runtime.endMutation()
                if (runtime.foreground) display(runtime.workspaceBridge!!.state)
                if (token == runtime.epoch && selection === chosen) runtime.worker.execute { runtime.refresh(token) }
            }
        }
        return true
    }

    override fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt) {
        val state = runtime.workspaceBridge?.state ?: return
        val endpoint = state.endpoint ?: return
        if (!runtime.foreground || selection !== chosen || runtime.mutating || preview.chat?.instanceId != attempt.draft.basis.instanceId) return
        val conversation = PiConversation(endpoint, chosen.target, attempt.draft.basis.instanceId)
        if (pendingSends[conversation]?.attempt !== attempt) return
        pendingSends.remove(conversation)
        display(state)
    }

    override fun beforeInvalidation() { preview.commands?.invalidateRoute() }

    override fun clearTransientReads() {
        history = null
        modelPicker = null
    }

    override fun invalidatePane(reason: BridgeLifecycle) {
        if (reason.clearsPane) resetPane() else {
            stopDraftFeed()
            selection = selection?.let {
                if (it.terminal) return@let it
                it.sync.disconnect()
                val route = when (val previous = it.route) {
                    is PiPaneRoute.Chat -> previous.copy(pause = PiChatPause.UNAVAILABLE)
                    PiPaneRoute.NoStructuredChat, PiPaneRoute.Exited -> previous
                }
                if (it.sessionChange.reopenStatus == PiChatReopen.READING) it.sessionChange.reopenStatus = PiChatReopen.FAILED
                PaneSelection(it.endpoint, it.target, it.revision, route, it.sync,
                    sessionChange = it.sessionChange, reopenRead = it.reopenRead)
            }
            val terminal = preview.terminal
            preview = if (terminal != null) preview.copy(terminal = terminal.afterRead(TerminalRead.Unavailable))
            else PanePreview(selection, selection?.route, selection?.sync?.view, commands = preview.commands)
        }
    }

    override fun onInvalidated(state: WorkspaceState?) = updatePresentation(state ?: _presentation.value.state)

    override fun onInventory(state: WorkspaceState, error: String?) = display(state, error)

    override fun readSelection(token: Long) {
        val connection = runtime.workspaceBridge!!
        selection?.let {
            if (it.terminal) readTerminal(token, connection.state, it)
            else readPreview(token, connection.state, it)
        }
        modelPicker?.let { readModelPicker(token, it) }
    }

    // Runs with the network lease. Publish Pi detection before any subsequent terminal write can run.
    private fun readTerminal(token: Long, state: WorkspaceState, chosen: PaneSelection) {
        if (token != runtime.epoch || selection !== chosen) return
        val mode = chosen.freshMode(state)
        val read = when {
            mode == PaneMode.PI || chosen.terminalRead == TerminalRead.PiDetected -> TerminalRead.PiDetected
            mode != null -> transport.readTerminal(chosen.endpoint, chosen.target)
            state.status == ConnectionStatus.CONNECTED && !state.stale && !state.needsReconciliation -> TerminalRead.TargetUnavailable
            else -> TerminalRead.Unavailable
        }
        chosen.terminalRead = read
        runtime.main.post {
            if (token != runtime.epoch || !runtime.foreground || selection !== chosen) return@post
            val latest = runtime.workspaceBridge!!.state
            val terminal = preview.terminal ?: return@post
            if (chosen.freshMode(latest) == PaneMode.PI) {
                // Replace the raw route permanently, even if the structured open fails.
                val chat = PaneSelection(chosen.endpoint, chosen.target, chosen.revision, opening = true)
                if (openPane(latest, chat)) return@post
            }
            preview = preview.copy(terminal = terminal.afterRead(read))
            display(latest)
        }
    }

    override fun editTerminalDraft(chosen: PaneSelection, text: String) {
        val state = runtime.workspaceBridge?.state ?: return
        val terminal = liveTerminal(chosen, state) ?: return
        preview = preview.copy(terminal = terminal.copy(draft = text))
        display(state)
    }

    override fun submitTerminal(chosen: PaneSelection) {
        val text = preview.terminal?.draft?.takeIf { it.isNotEmpty() && validateTerminalCommand(it) == null } ?: return
        sendTerminal(chosen, command = true) { transport.sendTerminalCommand(chosen.endpoint, chosen.target, text) }
    }

    override fun sendTerminalKey(chosen: PaneSelection, key: TerminalInputKey) {
        if (key == TerminalInputKey.ENTER && preview.terminal?.draft?.isNotEmpty() == true) return
        sendTerminal(chosen, command = false) { transport.sendTerminalKey(chosen.endpoint, chosen.target, key) }
    }

    private fun liveTerminal(chosen: PaneSelection, state: WorkspaceState): TerminalPane? = preview.terminal?.takeIf {
        runtime.foreground && runtime.wanted && selection === chosen && !inputBusy && chosen.allowsTerminalInput(state) &&
            it.status == TerminalStatus.LIVE
    }

    private fun sendTerminal(chosen: PaneSelection, command: Boolean, send: () -> ChangeOutcome) {
        val connection = runtime.workspaceBridge ?: return
        val terminal = liveTerminal(chosen, connection.state) ?: return
        if (!runtime.reserveNetwork()) {
            preview = preview.copy(terminal = terminal.copy(sendOutcome = ChangeOutcome.RECONCILIATION_REQUIRED))
            display(connection.state)
            return
        }
        val token = runtime.epoch
        runtime.beginMutation()
        preview = preview.copy(terminal = terminal.copy(status = TerminalStatus.REFRESHING, sendOutcome = null))
        display(connection.state)
        runtime.worker.execute {
            val outcome = try {
                if (token == runtime.epoch && selection === chosen && chosen.allowsTerminalInput(connection.state) &&
                    chosen.terminalRead is TerminalRead.Output) {
                    chosen.terminalRead = null
                    connection.attemptChange(send)
                } else ChangeOutcome.TARGET_UNAVAILABLE
            } finally {
                runtime.releaseNetwork()
            }
            runtime.main.post {
                runtime.endMutation()
                if (selection === chosen) {
                    preview = preview.copy(terminal = preview.terminal?.afterSend(outcome, command))
                }
                if (runtime.foreground) display(connection.state)
                if (token == runtime.epoch && selection === chosen) runtime.worker.execute { runtime.refresh(token) }
            }
        }
    }

    private fun readPreview(token: Long, state: WorkspaceState, chosen: PaneSelection, explicitReopen: Boolean = false): PiChatRead? {
        if (token != runtime.epoch || selection !== chosen) return null
        val route = chosen.chatReadRoute(explicitReopen) ?: return null
        if (!chosen.matches(state) || (explicitReopen && state.needsReconciliation)) {
            chosen.route = route.unavailable()
            return null
        }
        chosen.readStarted = true
        val result = transport.readPiChat(chosen.endpoint, chosen.target, route.instanceId,
            opening = chosen.opening && route.instanceId == null)
        applyChatRead(token, state, chosen, route, result)
        return result
    }

    private fun applyChatRead(
        token: Long,
        state: WorkspaceState,
        chosen: PaneSelection,
        route: PiPaneRoute.Chat,
        result: PiChatRead,
    ) {
        if (token != runtime.epoch || selection !== chosen) return
        val next = route.afterRead(result)
        chosen.route = next
        runtime.main.post {
            if (token != runtime.epoch || !runtime.foreground || selection !== chosen || chosen.route !== next) return@post
            if (next == PiPaneRoute.Exited && route.instanceId != null) {
                uncertainCommands.remove(PiConversation(chosen.endpoint, chosen.target, route.instanceId))
                stopRequests.exited(chosen, route.instanceId)
            }
            val chat = next as? PiPaneRoute.Chat
            val available = chat?.snapshot
            if (available != null) stopRequests.observed(chosen, available)
            if (chosen.sessionChange.reopenStatus != null && available != null) {
                chosen.sessionChange.outcome = null
                chosen.sessionChange.reopenStatus = null
            }
            // Only a later read bound to this exact instance is evidence of appearance.
            if (available != null && route.instanceId == available.instanceId) {
                val conversation = PiConversation(chosen.endpoint, chosen.target, available.instanceId)
                val attempt = pendingSends[conversation]?.attempt
                if (attempt?.isSeenIn(available) == true) {
                    pendingSends.remove(conversation)
                    seenSend = SeenSend(conversation, attempt.draft.epoch)
                }
            }
            // Keep the last displayed conversation solely for continuity, never as a draft basis.
            val draft = chosen.sync.view
            val shown = if (chat != null && chat.snapshot == null && (draft.link == DraftLink.LIVE || draft.canType)) {
                chat.copy(snapshot = preview.chat?.snapshot?.takeIf { it.instanceId == chat.instanceId })
            } else next
            preview = preview.copy(route = shown)
            display(state)
            val unread = (result as? PiChatRead.Available)?.unreadToken
            val latest = runtime.workspaceBridge!!.state
            if (chosen.opening && route.instanceId == null && available != null && unread != null &&
                chosen.matches(latest) && !latest.needsReconciliation) {
                acknowledgeOpen(token, chosen, available.instanceId, unread)
            }
        }
    }

    private fun acknowledgeOpen(token: Long, chosen: PaneSelection, instance: String, unread: String) {
        runtime.worker.execute {
            runtime.readWhenIdle {
                val state = runtime.workspaceBridge!!.state
                val chat = chosen.route as? PiPaneRoute.Chat
                if (token == runtime.epoch && selection === chosen && chosen.matches(state) && !state.needsReconciliation &&
                    chat != null && chat.snapshot?.instanceId == instance && chat.pause == null) {
                    transport.acknowledgePiUnread(chosen.endpoint, chosen.target, chosen.revision, instance, unread)
                }
            }
        }
    }

    private fun commandComposer(conversation: PiConversation): PiComposerCommands {
        commandInput?.let { if (it.first == conversation) return it.second }
        uncertainCommands.removeAll { it.endpoint == conversation.endpoint && it.target == conversation.target &&
            it.instanceId != conversation.instanceId }
        return PiComposerCommands(
            list = { commands, request -> listPiCommands(conversation, commands, request) },
            run = { commands -> runPiCommand(conversation, commands) },
            onReviewed = { uncertainCommands.remove(conversation) },
            canInteract = { commands -> commandInput?.second === commands && !checkingNavigation && selection?.let(::sessionActionsLocked) != true },
        ).also {
            if (conversation in uncertainCommands) it.restoreUncertainty()
            commandInput = conversation to it
        }
    }

    private fun updatePresentation(state: WorkspaceState, error: String? = null) {
        val pane = preview
        val conversation = pane.chat?.instanceId?.let { instance ->
            pane.selection?.let { chosen -> PiConversation(chosen.endpoint, chosen.target, instance) }
        }
        val sendNotice = pendingSends[conversation]?.notice() ?: PiSendNotice.SeenInChat.takeIf {
            conversation != null && seenSend?.conversation == conversation && seenSend?.epoch == pane.chat?.snapshot?.sendEpoch
        }
        val commands = conversation?.let(::commandComposer) ?: pane.commands.takeIf { pane.route == PiPaneRoute.Exited }
        if (pane.commands !== commands) preview = pane.copy(commands = commands)
        val change = pane.selection?.sessionChange
        val changes = gitChanges?.takeIf { changes ->
            val target = changes.target
            pane.selection?.let { it.endpoint == target.endpoint && it.target == target.pane && it.revision == target.bridgeRevision } == true &&
                pane.chat?.instanceId == target.instanceId && change?.outcome?.requiresReopen != true &&
                (state.status != ConnectionStatus.CONNECTED || (state.snapshot?.revision == target.bridgeRevision && state.canRead(target.pane)))
        }
        gitChanges = changes
        val stop = pane.selection?.let { stopRequests.view(it, state, pane.chat, closingPane || sessionActionsLocked(it)) }
        val next = WorkspacePresentation(
            state = state,
            busy = inputBusy,
            pane = pane.copy(
                commands = commands,
                sending = pane.selection != null && pane.selection === sendingPane,
                sendNotice = sendNotice,
                requestingSession = change != null && change === newSessionRequest,
                chatReopen = change?.reopenStatus,
                newSessionOutcome = change?.outcome,
                stop = stop ?: PiStopView(),
                changes = changes,
                history = history,
                historyContinuation = historyContinuation,
                modelPicker = modelPicker?.takeIf { it.selection === pane.selection }?.view,
                settingModel = modelMutation?.selection?.sync?.let { it === pane.selection?.sync } == true,
            ),
        )
        val navigation = WorkspaceNavigation(
            pane = pane.selection?.let { chosen ->
                PaneNavigation(chosen.uiKey, chosen.endpoint, chosen.target, chosen.revision, pane.chat?.instanceId,
                    pane.terminal != null, next.pane.liveWorkspaceTarget(state))
            },
            projectBridge = if (runtime.wanted) projectPickerBridge(state) else null,
            savedChats = SavedChatBridge.from(state).takeIf { runtime.wanted },
            savedChatsInFolder = SavedChatBridge.from(state)?.takeIf { runtime.wanted }?.let { bridge ->
                savedChatSource(state)?.let { SavedChatRequest(bridge, it) }
            },
        )
        reportBridge(state, error, inputBusy, pane.selection != null)
        _agentListResult.value = AgentListResult(state, error, next.busy)
        _presentation.value = next
        _navigation.value = navigation
    }

    private fun display(state: WorkspaceState, error: String? = null) {
        val chosen = selection
        if (chosen != null && !chosen.terminal) {
            val chat = preview.chat
            val unavailable = !chosen.matches(state) || state.needsReconciliation
            if (unavailable || chat?.pause != null || chat?.snapshot == null) preview.commands?.invalidateRoute()
            if (!runtime.foreground || !runtime.wanted || unavailable || chat?.instanceId == null ||
                chosen.sessionChange.outcome?.requiresReopen == true) {
                if (draftFeed != null || draftRetry != null) {
                    stopDraftFeed()
                    chosen.sync.disconnect()
                }
            } else {
                startDraftFeed(chosen, chat.instanceId)
            }
            val draft = chosen.sync.view
            preview = preview.copy(
                route = if (unavailable && runtime.foreground && chat != null) {
                    chat.unavailable().copy(snapshot = chat.snapshot?.takeIf { draft.canType })
                } else preview.route,
                draft = draft,
            )
        }
        updatePresentation(state, error)
    }
}
