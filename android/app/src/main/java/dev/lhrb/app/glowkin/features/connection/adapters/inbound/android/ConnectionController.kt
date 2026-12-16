package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dagger.Lazy
import dagger.hilt.android.scopes.ViewModelScoped
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents.AgentListResult
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.changes.ChangesActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.ChatActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat.PiComposerCommands
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history.HistoryActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeSettingsActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings.BridgeStatus
import dev.lhrb.app.glowkin.uncertainMessage
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalActions
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalPane
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal.TerminalStatus
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectLaunch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.coroutines.resume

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

    fun matches(state: ConnectionState): Boolean =
        state.endpoint == endpoint && state.snapshot?.revision == revision && state.canRead(target)

    fun freshMode(state: ConnectionState): PaneMode? {
        if (state.endpoint != endpoint || state.snapshot?.revision != revision || state.needsReconciliation) return null
        return state.readablePane(target)?.mode
    }

    fun allowsTerminalInput(state: ConnectionState): Boolean =
        terminal && state.snapshot?.terminalInputEnabled == true &&
            freshMode(state)?.let { it != PaneMode.PI } == true

    fun confirmsCommandRoute(state: ConnectionState, instance: String): Boolean {
        val chat = route as? PiPaneRoute.Chat ?: return false
        return matches(state) && !state.needsReconciliation && chat.pause == null &&
            chat.instanceId == instance && chat.snapshot?.instanceId == instance
    }

    fun liveStopRun(state: ConnectionState): PiStopRun? =
        (route as? PiPaneRoute.Chat)?.takeIf { matches(state) && !state.needsReconciliation }?.stoppableRun

    fun newSessionDraft(state: ConnectionState, draft: PiDraftView?): PiDraftBasis? =
        (route as? PiPaneRoute.Chat)?.takeIf { matches(state) && !state.needsReconciliation }
            ?.emptyDraftForNewSession(draft)

    fun reopenRevision(state: ConnectionState): String? = state.snapshot?.revision?.takeIf {
        sessionChange.outcome?.requiresReopen == true && state.endpoint == endpoint &&
            !state.needsReconciliation && state.canRead(target)
    }

    fun freshChatForReopen(state: ConnectionState): PaneSelection? = reopenRevision(state)?.let {
        PaneSelection(endpoint, target, it, sessionChange = PiNewSessionTransition(sessionChange.outcome), reopenRead = true)
    }

    fun chatReadRoute(explicitReopen: Boolean): PiPaneRoute.Chat? = (route as? PiPaneRoute.Chat)?.takeIf {
        // During the marker gap, only another explicit tap may read without an instance binding.
        !reopenRead || it.instanceId != null || explicitReopen
    }

    companion object {
        fun forOpen(shown: ConnectionState, current: ConnectionState, target: PaneTarget): PaneSelection? {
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

    fun liveWorkspaceTarget(state: ConnectionState): PiWorkspaceTarget? {
        val chosen = selection ?: return null
        val chat = chat ?: return null
        val instance = chat.instanceId ?: return null
        if (sessionActionsLocked || chat.pause != null || chat.snapshot?.instanceId != instance ||
            !chosen.confirmsCommandRoute(state, instance)) return null
        return PiWorkspaceTarget(chosen.endpoint, chosen.target, chosen.revision, instance)
    }

    fun chatCloseTarget(state: ConnectionState): ClosePaneTarget? {
        val live = liveWorkspaceTarget(state) ?: return null
        val row = state.readablePane(live.pane) ?: return null
        return state.closePaneTarget(row)?.takeIf { it.instanceId == live.instanceId }
    }

    fun terminalCloseTarget(state: ConnectionState): ClosePaneTarget? {
        val chosen = selection ?: return null
        if (!chosen.terminal || terminal?.status != TerminalStatus.LIVE || chosen.freshMode(state) != PaneMode.TERMINAL) return null
        val row = state.readablePane(chosen.target) ?: return null
        return state.closePaneTarget(row)
    }

    val chatCloseBusy: Boolean get() = draft?.pending != null || stop.pending || changes?.request == GitChangesRequest.COMMIT

    fun modelSettingsTarget(state: ConnectionState): PiWorkspaceTarget? =
        liveWorkspaceTarget(state)?.takeIf { chat?.snapshot?.inputEnabled == true }

    fun sendablePiDraft(state: ConnectionState): PiSendDraft? {
        if (!offersSend || state.needsReconciliation || selection?.matches(state) != true) return null
        val basis = draft?.sendable ?: return null
        val epoch = chat?.snapshot?.sendEpoch ?: return null
        return PiSendDraft(basis, epoch)
    }

    fun newSessionDraft(state: ConnectionState, busy: Boolean): PiDraftBasis? {
        if (busy || sessionActionsLocked || chat?.pause != null || chat?.snapshot == null ||
            sending || sendNotice == PiSendNotice.HandedToPi || sendNotice is PiSendNotice.Unconfirmed ||
            commands?.view?.let { it.blocksChatSend || it.loading || it.running || it.outcome == PiCommandRun.Uncertain } == true) return null
        return selection?.newSessionDraft(state, draft)
    }

    fun historyDraft(state: ConnectionState, busy: Boolean): PiDraftBasis? =
        if (stop.pending || changes?.request == GitChangesRequest.COMMIT) null else newSessionDraft(state, busy)
}

internal data class WorkspacePresentation(
    val state: ConnectionState = ConnectionState(),
    val error: String? = null,
    val busy: Boolean = false,
    val pane: PanePreview = PanePreview(),
    val projectBridge: ProjectBridge? = null,
)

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
@ViewModelScoped
internal class ConnectionController @Inject constructor(
    private val transport: HttpSnapshotTransport,
    useCaseProvider: Lazy<ConnectionUseCase>,
) : AgentListActions, ChatActions, TerminalActions, HistoryActions, ChangesActions, BridgeSettingsActions {
    private val _presentation = MutableStateFlow(WorkspacePresentation())
    override val presentation: StateFlow<WorkspacePresentation> = _presentation.asStateFlow()
    private val _bridgeStatus = MutableStateFlow(BridgeStatus())
    override val bridgeStatus = _bridgeStatus.asStateFlow()
    private val _agentListResult = MutableStateFlow(AgentListResult())
    override val agentListResult = _agentListResult.asStateFlow()
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var useCase: ConnectionUseCase? = null
    @Volatile private var epoch = 0L
    private var polling: ScheduledFuture<*>? = null
    private var foreground = false
    private var wanted = true
    private var mutating = false
    private var closingPane = false
    private var pickerBridge: PickerBridge? = null
    // A mutation reserves the idle HTTP worker before handing it any input. Reads try the same
    // reservation on the worker, so even already scheduled reads cannot jump ahead of it.
    private val network = Semaphore(1)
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
    private val inputBusy: Boolean get() = mutating || checkingNavigation
    private var newSessionRequest: PiNewSessionTransition? = null
    private val feedWorker = Executors.newSingleThreadExecutor()
    private val editWorker = Executors.newSingleThreadExecutor()
    private val stopWorker = Executors.newSingleThreadExecutor()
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

    init {
        // Constructing the use case loads the saved endpoint; keep that I/O on the worker.
        worker.execute {
            useCase = useCaseProvider.get()
        }
    }

    fun attachActivity() {
        // A recreated Activity can restore the destination backed by this retained selection.
        wanted = true
    }

    fun start() {
        foreground = true
        schedule()
    }

    fun stop() {
        foreground = false
        invalidate()
    }

    fun close() {
        stop()
        feedWorker.shutdownNow()
        editWorker.shutdownNow()
        stopWorker.shutdown()
        worker.shutdownNow()
    }

    override fun disconnect() {
        wanted = false
        invalidate(forgetPane = true)
    }

    override fun retry() {
        wanted = true
        schedule()
    }

    override fun replace(endpoint: Endpoint) {
        wanted = true
        invalidate(forgetPane = true)
        val token = epoch
        worker.execute {
            if (token != epoch) return@execute
            try {
                useCase!!.saveEndpoint(endpoint.host, endpoint.port)
                publish(token)
                main.post { if (token == epoch && foreground) schedule() }
            } catch (failure: IllegalStateException) {
                publish(token, failure.message)
            }
        }
    }

    override fun startAgent(shown: ConnectionState, anchor: WorkspacePane) {
        val connection = useCase ?: return
        if (!foreground || !wanted || mutating || shown.startAgentTarget(anchor) == null) return
        val token = epoch
        val readyAfter = SystemClock.elapsedRealtime() + 500
        mutating = true // Set synchronously, before Compose can deliver another tap.
        display(connection.state)
        worker.execute {
            try {
                // The worker serializes the launch with inventory reads; recheck after any queued read.
                if (token == epoch) {
                    connection.startAgent(shown, anchor) { endpoint, target ->
                        if (token == epoch) transport.startAgent(endpoint, target) else ChangeOutcome.NOT_CONNECTED
                    }
                    refresh(token)
                }
            } finally {
                main.postDelayed({
                    mutating = false
                    if (foreground) display(connection.state)
                }, (readyAfter - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            }
        }
    }

    override fun closePane(target: ClosePaneTarget) = closePane(target, chosen = null)

    override fun closePane(target: ClosePaneTarget, chosen: PaneSelection?) {
        val connection = useCase ?: return
        if (!foreground || !wanted || inputBusy || target.impact == ClosePaneImpact.FINAL_PANE) return
        if (chosen != null && (selection !== chosen || chosen.sync.view.pending != null ||
            stopRequests.view(chosen, connection.state, preview.chat, sessionActionsLocked(chosen)).pending ||
            gitChanges?.request == GitChangesRequest.COMMIT)) return
        val token = epoch
        mutating = true // Reserve the mutation before queuing it behind an inventory read.
        closingPane = true
        display(connection.state)
        worker.execute {
            try {
                if (token == epoch) {
                    connection.closePane(target) {
                        when {
                            token != epoch -> ChangeOutcome.NOT_CONNECTED
                            chosen != null && !matchesCloseSelection(chosen, connection.state, target) ->
                                ChangeOutcome.TARGET_UNAVAILABLE
                            else -> transport.closePane(target)
                        }
                    }
                    // Read only. An unconfirmed close must never be resent during reconciliation.
                    refresh(token)
                }
            } finally {
                main.post {
                    closingPane = false
                    mutating = false
                    if (foreground) display(connection.state)
                }
            }
        }
    }

    private fun matchesCloseSelection(chosen: PaneSelection, state: ConnectionState, target: ClosePaneTarget): Boolean {
        if (selection !== chosen) return false
        return if (chosen.terminal) {
            // A queued read can detect Pi before the terminal UI receives the update.
            chosen.terminalRead is TerminalRead.Output && preview.terminalCloseTarget(state) == target
        } else {
            preview.chatCloseTarget(state) == target
        }
    }

    private fun projectPickerBridge(shown: ConnectionState): ProjectBridge? {
        val target = ProjectTarget.from(shown)
        val bridge = target?.let {
            pickerBridge?.takeIf { it.target == target && it.token == epoch } ?: PickerBridge(target, epoch)
        }
        pickerBridge = bridge
        return bridge?.takeIf { it.target.isAvailable(shown) }
    }

    private inner class PickerBridge(val target: ProjectTarget, val token: Long) : ProjectBridge {
        private fun canUse(connection: ConnectionUseCase): Boolean =
            foreground && wanted && token == epoch && pickerBridge === this && target.isAvailable(connection.state)

        override suspend fun listFolders(folder: String): List<ProjectFolder> {
            val connection = checkNotNull(useCase)
            check(canUse(connection))
            val folders = transport.listProjectFolders(target.endpoint, folder)
            check(canUse(connection))
            return folders
        }

        override suspend fun launch(folder: String): ProjectLaunch = suspendCancellableCoroutine { result ->
            val connection = useCase
            if (connection == null || !canUse(connection) || inputBusy || !result.isActive) {
                result.resume(ProjectLaunch.REJECTED)
                return@suspendCancellableCoroutine
            }
            mutating = true // Reserve the mutation before queuing it behind any in-flight snapshot read.
            display(connection.state)
            worker.execute {
                // Don't dispatch a queued tap after invalidation. Once sent, finish reconciliation
                // even if the dialog's coroutine is cancelled.
                var outcome = ChangeOutcome.UNCERTAIN
                try {
                    outcome = if (token == epoch && result.isActive) connection.openProject(target) {
                        if (token == epoch && result.isActive) transport.openProject(target.endpoint, target.session, folder)
                        else ChangeOutcome.NOT_CONNECTED
                    } else ChangeOutcome.NOT_CONNECTED
                } catch (failure: Exception) {
                    Log.w("Glowkin", "Open project failed: ${failure.javaClass.simpleName}")
                    if (failure is InterruptedException) Thread.currentThread().interrupt()
                } finally {
                    main.post {
                        mutating = false
                        if (foreground) display(connection.state)
                        result.resume(when (outcome) {
                            ChangeOutcome.APPLIED -> ProjectLaunch.ACCEPTED
                            ChangeOutcome.UNCERTAIN -> ProjectLaunch.UNCERTAIN
                            else -> ProjectLaunch.REJECTED
                        })
                    }
                }
                if (outcome == ChangeOutcome.APPLIED || outcome == ChangeOutcome.UNCERTAIN) refresh(token)
            }
        }
    }

    override fun selectPane(shown: ConnectionState, target: PaneTarget): Boolean {
        if (newSessionRequest != null) return false
        val current = useCase?.state ?: return false
        val chosen = PaneSelection.forOpen(shown, current, target) ?: return false
        return openPane(shown, chosen)
    }

    private fun openPane(shown: ConnectionState, chosen: PaneSelection): Boolean {
        val current = useCase?.state ?: return false
        if (!foreground || !wanted || !chosen.matches(shown) || !chosen.matches(current)) return false
        val token = epoch
        preview.commands?.invalidateRoute()
        stopDraftFeed()
        if (chosen.reopenRead) {
            // Reopen may find the same instance. Do not retain its phone composer or Send feedback.
            fun isSamePane(it: PiConversation) = it.endpoint == chosen.endpoint && it.target == chosen.target
            if (commandInput?.first?.let(::isSamePane) == true) commandInput = null
            if (seenSend?.conversation?.let(::isSamePane) == true) seenSend = null
            chosen.sessionChange.reopenStatus = PiChatReopen.READING
        }
        gitChanges = null
        history = null
        historyContinuation = null
        modelPicker = null
        selection = chosen
        preview = if (chosen.terminal) PanePreview(selection = chosen, terminal = TerminalPane())
        else PanePreview(chosen, chosen.route)
        updatePresentation(shown)
        worker.execute {
            readWhenIdle {
                val state = useCase!!.state
                if (chosen.terminal) {
                    if (chosen.terminalRead == null) readTerminal(token, state, chosen)
                } else if (!chosen.readStarted) readPreview(token, state, chosen, explicitReopen = chosen.reopenRead)
            }
            if (chosen.reopenRead) main.post {
                if (chosen.sessionChange.reopenStatus == PiChatReopen.READING) {
                    chosen.sessionChange.reopenStatus = PiChatReopen.FAILED
                }
                if (token == epoch && selection === chosen && foreground) display(useCase!!.state)
            }
        }
        return true
    }

    fun clearPane() {
        resetPane()
        val current = _presentation.value
        updatePresentation(current.state, current.error)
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
        draftRetry?.let(main::removeCallbacks)
        draftRetry = null
        draftTimeout?.let(main::removeCallbacks)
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
        feedWorker.execute {
            val unsupported = try {
                feed.read { frame ->
                    // Bound queued delivery without dropping the matching echo of an applied mutation.
                    val delivery = FutureTask {
                        if (selection === chosen && draftFeed === feed) {
                            chosen.sync.receive(source, frame)
                            display(useCase!!.state)
                            dispatchDraft(chosen)
                        }
                    }
                    main.post(delivery)
                    delivery.get()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@execute
            }
            main.post {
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
                if (selection === chosen) display(useCase!!.state)
            }
            draftRetry = retry
            main.postDelayed(retry, 500)
        }
        display(useCase!!.state)
    }

    override fun editPiDraft(chosen: PaneSelection, before: String, text: String) {
        val state = useCase?.state ?: return
        if (!foreground || !wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen)) return
        if (!chosen.matches(state)) display(state)
        chosen.sync.edit(before, text)
        preview = preview.copy(sendFeedback = null)
        display(state)
        dispatchDraft(chosen)
    }

    override fun discardDraftRecovery(chosen: PaneSelection) {
        if (selection !== chosen || sessionActionsLocked(chosen)) return
        chosen.sync.discardRecovery()
        display(useCase!!.state)
    }

    override fun applyDraftRecovery(chosen: PaneSelection, basis: PiDraftBasis, phoneText: String) {
        val state = useCase?.state ?: return
        if (!foreground || !wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen) ||
            !chosen.confirmsCommandRoute(state, basis.instanceId) || draftFeed == null) return
        if (!chosen.sync.applyRecovery(basis, phoneText)) return
        display(state)
        dispatchDraft(chosen)
    }

    private fun dispatchDraft(chosen: PaneSelection) {
        val feed = draftFeed ?: return
        if (selection !== chosen || inputBusy || sessionActionsLocked(chosen) || !chosen.matches(useCase!!.state)) return
        val edit = chosen.sync.begin(SystemClock.elapsedRealtime()) ?: return
        draftTimeout?.let(main::removeCallbacks)
        val timeout = Runnable {
            if (selection === chosen && draftFeed === feed) {
                chosen.sync.expire(edit, SystemClock.elapsedRealtime())
                if (chosen.sync.view.link == DraftLink.DISCONNECTED) loseDraftFeed(chosen)
            }
        }
        draftTimeout = timeout
        main.postDelayed(timeout, 4_000)
        val token = epoch
        editWorker.execute {
            val revision = if (token == epoch && selection === chosen && draftFeed === feed && chosen.matches(useCase!!.state)) {
                transport.editLiveDraft(chosen.endpoint, chosen.target, chosen.revision, edit)
            } else null
            main.post {
                if (selection !== chosen || draftFeed !== feed) return@post
                chosen.sync.acknowledge(edit, revision)
                if (chosen.sync.view.link == DraftLink.DISCONNECTED) loseDraftFeed(chosen)
                else {
                    display(useCase!!.state)
                    dispatchDraft(chosen)
                }
            }
        }
    }

    /** Returns whether the request started, not whether Pi received the draft. */
    override fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt?): Boolean {
        val state = useCase?.state ?: return false
        val endpoint = state.endpoint ?: return false
        val conversation = PiConversation(endpoint, chosen.target, shown.basis.instanceId)
        val feed = draftFeed ?: return false
        if (!foreground || !wanted || inputBusy || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.sendablePiDraft(state) != shown) return false
        when (val notice = pendingSends[conversation]?.notice()) {
            PiSendNotice.HandedToPi -> return false
            is PiSendNotice.Unconfirmed -> if (notice.attempt !== reviewed || reviewed.text != shown.basis.text) return false
            else -> if (reviewed != null) return false
        }
        if (!network.tryAcquire()) {
            preview = preview.copy(sendFeedback = "Bridge is busy. Try again.")
            display(state)
            return false
        }
        val token = epoch
        mutating = true
        sendingPane = chosen
        preview = preview.copy(sendFeedback = null)
        display(state)
        worker.execute {
            fun canStillSend(): Boolean {
                val latest = useCase!!.state
                return token == epoch && selection === chosen && draftFeed === feed && chosen.matches(latest) &&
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
                        applyChatRead(token, useCase!!.state, chosen, route, read)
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
                network.release()
            }
            main.post {
                sendingPane = null
                mutating = false
                when (outcome) {
                    PiSendOutcome.HANDED_TO_PI, PiSendOutcome.UNCERTAIN -> {
                        // Give local Pi preflight a short observation window. Silence never proves failure.
                        val deadline = if (outcome == PiSendOutcome.HANDED_TO_PI) SystemClock.elapsedRealtime() + 6_000 else null
                        pendingSends[conversation] = PendingSend(checkNotNull(attempt), deadline)
                        if (seenSend?.conversation == conversation) seenSend = null
                    }
                    else -> Unit
                }
                if (token == epoch && selection === chosen) {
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
                if (foreground) display(useCase!!.state)
                if (token == epoch && selection === chosen) worker.execute { refresh(token) }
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
            readWhenIdle { if (canDispatch()) read = transport.readGitChanges(target) }
            pending.afterRefresh(read)
        }
    }

    override fun selectGitPaths(target: PiWorkspaceTarget, shown: GitChangesSnapshot, paths: Set<String>) {
        if (liveChangesRoute(target) == null) return
        val current = gitChanges?.takeIf { it.target == target } ?: return
        gitChanges = current.select(shown, paths)
        display(useCase!!.state)
    }

    override fun editGitMessage(target: PiWorkspaceTarget, message: String) {
        val current = gitChanges?.takeIf { it.target == target && it.request == null } ?: return
        if (liveChangesRoute(target) == null) return
        gitChanges = current.copy(message = message)
        display(useCase!!.state)
    }

    override fun commitGitChanges(target: PiWorkspaceTarget, shown: GitChangesSnapshot) {
        if (closingPane) return
        val chosen = liveChangesRoute(target) ?: return
        val commit = gitChanges?.takeIf { it.target == target }?.commit(shown) ?: return
        val pending = gitChanges!!.committing()
        runGitChangesRequest(chosen, pending) { canDispatch ->
            var failure: GitChangesFailure? = GitChangesFailure.STALE
            readWhenIdle { if (canDispatch()) failure = transport.commitGitChanges(target, commit) }
            pending.afterCommit(failure)
        }
    }

    private fun liveChangesRoute(target: PiWorkspaceTarget): PaneSelection? {
        val current = useCase?.state ?: return null
        val chosen = selection ?: return null
        if (!foreground || !wanted || sessionActionsLocked(chosen) || preview.liveWorkspaceTarget(current) != target) return null
        return chosen
    }

    private fun runGitChangesRequest(
        chosen: PaneSelection,
        pending: PiGitChanges,
        execute: (() -> Boolean) -> PiGitChanges,
    ) {
        val token = epoch
        val target = pending.target
        gitChanges = pending
        display(useCase!!.state)
        worker.execute {
            val result = execute {
                token == epoch && selection === chosen && chosen.confirmsCommandRoute(useCase!!.state, target.instanceId)
            }
            main.post {
                if (gitChanges !== pending) return@post
                gitChanges = result
                if (foreground) display(useCase!!.state)
                if (result.committed && pending.request == GitChangesRequest.COMMIT) refreshGitChanges(target)
            }
        }
    }

    override fun openPiModelPicker(chosen: PaneSelection) {
        val state = useCase?.state ?: return
        if (!foreground || !wanted || selection !== chosen || sessionActionsLocked(chosen) || modelPicker != null) return
        val target = preview.modelSettingsTarget(state) ?: return
        val picker = PiModelPickerSession(chosen, target)
        modelPicker = picker
        display(state)
        val token = epoch
        worker.execute { readWhenIdle { readModelPicker(token, picker) } }
    }

    override fun closePiModelPicker(chosen: PaneSelection) {
        if (modelPicker?.selection !== chosen) return
        modelPicker = null
        if (foreground) display(useCase!!.state)
    }

    override fun choosePiModelSetting(chosen: PaneSelection, revision: String, choice: PiModelChoice) {
        val state = useCase?.state ?: return
        val picker = modelPicker?.takeIf { it.selection === chosen } ?: return
        val view = picker.view
        val settings = (view.read as? PiModelSettingsResult.Available)?.settings ?: return
        val conversation = PiConversation(picker.target.endpoint, picker.target.pane, picker.target.instanceId)
        if (!foreground || !wanted || view.changing || inputBusy || sessionActionsLocked(chosen) ||
            !isLiveModelPicker(epoch, picker) || preview.modelSettingsTarget(state) != picker.target ||
            preview.chat?.snapshot?.canChangeModelSettings != true || chosen.sync.view.pending != null ||
            stopRequests.view(chosen, state, preview.chat, locked = false).pending ||
            pendingSends[conversation]?.notice() == PiSendNotice.HandedToPi ||
            settings.revision != revision || !settings.offers(choice)) return
        if (!network.tryAcquire()) {
            picker.view = view.copy(changeFailure = PiModelSettingsFailure.BRIDGE_BUSY)
            display(state)
            return
        }
        val token = epoch
        modelMutation = picker
        mutating = true
        picker.view = view.copy(changing = true, changeFailure = null)
        display(state)
        worker.execute {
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
                network.release()
            }
            main.post {
                modelMutation = null
                mutating = false
                if (token == epoch && modelPicker === picker) {
                    picker.view = PiModelPickerView(fresh, (result as? PiModelSettingsResult.Failed)?.failure)
                }
                if (foreground) display(useCase!!.state)
            }
        }
    }

    private fun isLiveModelPicker(token: Long, picker: PiModelPickerSession): Boolean {
        val chosen = picker.selection
        return token == epoch && modelPicker === picker && selection === chosen &&
            chosen.confirmsCommandRoute(useCase!!.state, picker.target.instanceId) &&
            (chosen.route as? PiPaneRoute.Chat)?.snapshot?.inputEnabled == true
    }

    // Called with the network lease, on open and as part of the existing foreground poll.
    private fun readModelPicker(token: Long, picker: PiModelPickerSession) {
        val view = picker.view
        val failure = (view.read as? PiModelSettingsResult.Failed)?.failure
        if (view.changing || failure == PiModelSettingsFailure.UNSUPPORTED || failure == PiModelSettingsFailure.EXITED ||
            !isLiveModelPicker(token, picker)) return
        val result = transport.readPiModelSettings(picker.target)
        main.post {
            if (isLiveModelPicker(token, picker) && picker.view === view) {
                picker.view = view.copy(read = result)
                display(useCase!!.state)
            }
        }
    }

    override fun refreshPiHistory(chosen: PaneSelection, target: PiWorkspaceTarget, checkAgain: Boolean) {
        val state = useCase?.state ?: return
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
        checkPiHistory(epoch, chosen, target, pending, reviewed = checkAgain)
    }

    override fun navigatePiHistory(
        chosen: PaneSelection,
        target: PiWorkspaceTarget,
        shown: PiHistorySnapshot,
        nodeId: String,
        summarize: Boolean,
    ) {
        val state = useCase?.state ?: return
        if (!isLiveHistoryRoute(chosen, target, state)) return
        val conversation = PiConversation(target.endpoint, target.pane, target.instanceId)
        val feed = draftFeed ?: return
        val draft = preview.historyDraft(state, inputBusy)?.takeIf {
            !stopRequests.view(chosen, state, preview.chat, locked = false).pending &&
                gitChanges?.request != GitChangesRequest.COMMIT && conversation !in pendingSends
        } ?: return
        if (target in historyOperations) return
        val move = history?.move(shown, nodeId, summarize, UUID.randomUUID().toString().replace("-", "")) ?: return
        if (!network.tryAcquire()) {
            history = history?.copy(notice = PiHistoryNotice.BUSY)
            display(state)
            return
        }
        val token = epoch
        val pending = PiHistory(snapshot = shown, operationId = move.operationId, reading = true)
        history = pending
        historyOperations[target] = move.operationId
        mutating = true
        display(state)
        worker.execute {
            val rejected = try {
                if (token == epoch && selection === chosen && draftFeed === feed &&
                    chosen.newSessionDraft(useCase!!.state, preview.draft) == draft) {
                    transport.navigatePiHistory(target, move)
                } else PiHistoryNotice.CONFLICT
            } finally {
                network.release()
            }
            main.post {
                mutating = false
                val shouldCheck = rejected == null || rejected == PiHistoryNotice.UNCERTAIN
                if (!shouldCheck) historyOperations.remove(target)
                if (token == epoch && selection === chosen && history === pending) {
                    if (shouldCheck) {
                        checkPiHistory(token, chosen, target, pending,
                            polling = PiHistoryPolling(SystemClock.elapsedRealtime() + 75_000))
                    } else history = PiHistory(notice = rejected)
                }
                if (foreground) display(useCase!!.state)
            }
        }
    }

    override fun acknowledgeHistoryContinuation(chosen: PaneSelection, target: PiWorkspaceTarget) {
        if (selection !== chosen || historyContinuation != target || preview.chat?.instanceId != target.instanceId) return
        historyContinuation = null
        updatePresentation(presentation.value.state, presentation.value.error)
    }

    private fun isLiveHistoryRoute(chosen: PaneSelection, target: PiWorkspaceTarget, state: ConnectionState): Boolean =
        foreground && wanted && selection === chosen && !sessionActionsLocked(chosen) && preview.liveWorkspaceTarget(state) == target

    private fun checkPiHistory(
        token: Long,
        chosen: PaneSelection,
        target: PiWorkspaceTarget,
        pending: PiHistory,
        polling: PiHistoryPolling? = null,
        reviewed: Boolean = false,
        delay: Long = 0,
    ) {
        worker.schedule({
            // Even polling is bound to the displayed selection, bridge, pane, and Pi instance.
            fun current() = token == epoch && selection === chosen
            fun live() = current() && chosen.confirmsCommandRoute(useCase!!.state, target.instanceId)
            if (!current()) return@schedule
            var read: PiHistoryRead = PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE)
            readWhenIdle { if (live()) read = transport.listPiHistory(target) }
            val nextPoll = polling?.after(read, pending.operationId, SystemClock.elapsedRealtime())
            val result = pending.afterRead(read, moreChecks = nextPoll != null, reviewed = reviewed)
            var refreshed: PiChatSnapshot? = null
            if (result.notice == PiHistoryNotice.SUCCEEDED) {
                readWhenIdle {
                    if (live()) {
                        val chat = readPreview(token, useCase!!.state, chosen) as? PiChatRead.Available
                        refreshed = chat?.snapshot?.takeIf { it.instanceId == target.instanceId }
                    }
                }
            }
            main.post {
                if (!current() || !foreground || history !== pending) return@post
                val state = useCase!!.state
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
        val connection = useCase ?: return
        if (!foreground || !wanted || closingPane || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.chat?.stoppableRun != shown) return
        val request = stopRequests.begin(chosen, connection.state, shown) ?: return
        val token = epoch
        display(connection.state)
        // Stop is bound to the displayed run, not to Send's HTTP response or tracking state.
        stopWorker.execute {
            val outcome = if (token == epoch && request.canDispatch(selection, connection.state)) {
                transport.stopPiRun(chosen.endpoint, chosen.target, chosen.revision, request.run)
            } else PiStopOutcome.STALE
            main.post {
                stopRequests.finish(request, outcome)
                if (foreground) display(connection.state)
                if (token == epoch && selection === chosen) worker.execute { refresh(token) }
            }
        }
    }

    private fun sessionActionsLocked(chosen: PaneSelection): Boolean =
        newSessionRequest === chosen.sessionChange || chosen.sessionChange.outcome?.requiresReopen == true

    /** Returns whether the request started, not whether Pi switched sessions. */
    override fun newPiSession(chosen: PaneSelection, shown: PiDraftBasis): Boolean {
        val state = useCase?.state ?: return false
        val feed = draftFeed ?: return false
        val conversation = PiConversation(chosen.endpoint, chosen.target, shown.instanceId)
        if (!foreground || !wanted || selection !== chosen || sessionActionsLocked(chosen) ||
            preview.newSessionDraft(state, inputBusy) != shown || conversation in pendingSends) return false
        val change = chosen.sessionChange
        if (!network.tryAcquire()) {
            change.outcome = PiNewSessionOutcome.BLOCKED
            display(state)
            return false
        }
        val token = epoch
        newSessionRequest = change
        change.outcome = null
        mutating = true
        display(state)
        worker.execute {
            val outcome = try {
                if (token == epoch && selection === chosen && draftFeed === feed &&
                    chosen.newSessionDraft(useCase!!.state, preview.draft) == shown) {
                    transport.newPiSession(chosen.endpoint, chosen.target, chosen.revision, shown.instanceId)
                } else PiNewSessionOutcome.BLOCKED
            } finally {
                network.release()
            }
            main.post {
                // Keep the result even if the old instance disappeared or the Activity stopped.
                change.outcome = outcome
                newSessionRequest = null
                mutating = false
                if (foreground) display(useCase!!.state)
                if (token == epoch && selection === chosen) worker.execute { refresh(token) }
            }
        }
        return true
    }

    override fun reopenPiChat(chosen: PaneSelection): Boolean {
        val state = useCase?.state ?: return false
        if (!foreground || !wanted || selection !== chosen || mutating ||
            chosen.sessionChange.reopenStatus == PiChatReopen.READING) return false
        val fresh = chosen.freshChatForReopen(state) ?: return false
        return openPane(state, fresh)
    }

    private fun commandRoute(conversation: PiConversation): PaneSelection? {
        val chosen = selection ?: return null
        if (!foreground || !wanted || sessionActionsLocked(chosen) || !isCommandRoute(chosen, conversation)) return null
        return chosen
    }

    private fun isCommandRoute(chosen: PaneSelection, conversation: PiConversation): Boolean {
        val state = useCase?.state ?: return false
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
        val token = epoch
        worker.execute {
            // Queue behind a poll, then recheck the same instance and route before sending.
            var result: PiCommandList = PiCommandList.Failed(PiCommandFailure.BUSY)
            readWhenIdle {
                if (token == epoch && isCommandRoute(chosen, conversation)) {
                    result = transport.listPiCommands(chosen.endpoint, chosen.target, chosen.revision, conversation.instanceId)
                }
            }
            main.post {
                if (token == epoch && selection === chosen) {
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
        if (chosen == null || chosen.sync.view.pending != null || !network.tryAcquire()) {
            commands.finished(attempt, PiCommandRun.Rejected(
                if (chosen == null) PiCommandFailure.STALE else PiCommandFailure.BUSY))
            return false
        }
        val token = epoch
        mutating = true
        display(useCase!!.state)
        worker.execute {
            val result = try {
                if (token == epoch && isCommandRoute(chosen, conversation)) {
                    transport.runPiCommand(chosen.endpoint, chosen.target, chosen.revision, conversation.instanceId, attempt)
                } else PiCommandRun.Rejected(PiCommandFailure.STALE)
            } finally {
                network.release()
            }
            main.post {
                // Record delivery even if the screen closed or the foreground epoch changed.
                commands.finished(attempt, result)
                if (result == PiCommandRun.Uncertain) {
                    uncertainCommands.add(conversation)
                    commandInput?.takeIf { it.first == conversation && it.second !== commands }
                        ?.second?.restoreUncertainty()
                }
                mutating = false
                if (foreground) display(useCase!!.state)
                if (token == epoch && selection === chosen) worker.execute { refresh(token) }
            }
        }
        return true
    }

    override fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt) {
        val state = useCase?.state ?: return
        val endpoint = state.endpoint ?: return
        if (!foreground || selection !== chosen || mutating || preview.chat?.instanceId != attempt.draft.basis.instanceId) return
        val conversation = PiConversation(endpoint, chosen.target, attempt.draft.basis.instanceId)
        if (pendingSends[conversation]?.attempt !== attempt) return
        pendingSends.remove(conversation)
        display(state)
    }

    private fun invalidate(forgetPane: Boolean = false) {
        preview.commands?.invalidateRoute()
        epoch++
        history = null
        modelPicker = null
        polling?.cancel(false)
        polling = null
        if (forgetPane) resetPane() else {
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
        val connection = useCase
        connection?.disconnect() // No I/O; invalidates even a currently blocked HTTP response.
        updatePresentation(connection?.state ?: _presentation.value.state)
    }

    private fun schedule() {
        invalidate()
        if (!foreground) return
        val token = epoch
        polling = worker.scheduleWithFixedDelay({ refresh(token) }, 0, 2, TimeUnit.SECONDS)
    }

    private inline fun readWhenIdle(read: () -> Unit) {
        if (!network.tryAcquire()) return
        try { read() } finally { network.release() }
    }

    private fun refresh(token: Long) = readWhenIdle {
        if (token != epoch) return
        val connection = useCase!!
        if (wanted && connection.state.endpoint != null) {
            if (connection.state.status != ConnectionStatus.CONNECTED) {
                publish(token, connecting = true)
                connection.connect()
            } else {
                connection.poll()
            }
        }
        // Stop may race the instant just before connect registers its read.
        // The worker is serial, so no newer request can be invalidated here.
        if (token != epoch) connection.disconnect()
        publish(token)
        selection?.let {
            if (it.terminal) readTerminal(token, connection.state, it)
            else readPreview(token, connection.state, it)
        }
        modelPicker?.let { readModelPicker(token, it) }
    }

    // Runs with the network lease. Publish Pi detection before any subsequent terminal write can run.
    private fun readTerminal(token: Long, state: ConnectionState, chosen: PaneSelection) {
        if (token != epoch || selection !== chosen) return
        val mode = chosen.freshMode(state)
        val read = when {
            mode == PaneMode.PI || chosen.terminalRead == TerminalRead.PiDetected -> TerminalRead.PiDetected
            mode != null -> transport.readTerminal(chosen.endpoint, chosen.target)
            state.status == ConnectionStatus.CONNECTED && !state.stale && !state.needsReconciliation -> TerminalRead.TargetUnavailable
            else -> TerminalRead.Unavailable
        }
        chosen.terminalRead = read
        main.post {
            if (token != epoch || !foreground || selection !== chosen) return@post
            val latest = useCase!!.state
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
        val state = useCase?.state ?: return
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

    private fun liveTerminal(chosen: PaneSelection, state: ConnectionState): TerminalPane? = preview.terminal?.takeIf {
        foreground && wanted && selection === chosen && !inputBusy && chosen.allowsTerminalInput(state) &&
            it.status == TerminalStatus.LIVE
    }

    private fun sendTerminal(chosen: PaneSelection, command: Boolean, send: () -> ChangeOutcome) {
        val connection = useCase ?: return
        val terminal = liveTerminal(chosen, connection.state) ?: return
        if (!network.tryAcquire()) {
            preview = preview.copy(terminal = terminal.copy(sendOutcome = ChangeOutcome.RECONCILIATION_REQUIRED))
            display(connection.state)
            return
        }
        val token = epoch
        mutating = true
        preview = preview.copy(terminal = terminal.copy(status = TerminalStatus.REFRESHING, sendOutcome = null))
        display(connection.state)
        worker.execute {
            val outcome = try {
                if (token == epoch && selection === chosen && chosen.allowsTerminalInput(connection.state) &&
                    chosen.terminalRead is TerminalRead.Output) {
                    chosen.terminalRead = null
                    connection.attemptChange(send)
                } else ChangeOutcome.TARGET_UNAVAILABLE
            } finally {
                network.release()
            }
            main.post {
                mutating = false
                if (selection === chosen) {
                    preview = preview.copy(terminal = preview.terminal?.afterSend(outcome, command))
                }
                if (foreground) display(connection.state)
                if (token == epoch && selection === chosen) worker.execute { refresh(token) }
            }
        }
    }

    private fun readPreview(token: Long, state: ConnectionState, chosen: PaneSelection, explicitReopen: Boolean = false): PiChatRead? {
        if (token != epoch || selection !== chosen) return null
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
        state: ConnectionState,
        chosen: PaneSelection,
        route: PiPaneRoute.Chat,
        result: PiChatRead,
    ) {
        if (token != epoch || selection !== chosen) return
        val next = route.afterRead(result)
        chosen.route = next
        main.post {
            if (token != epoch || !foreground || selection !== chosen || chosen.route !== next) return@post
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
            val latest = useCase!!.state
            if (chosen.opening && route.instanceId == null && available != null && unread != null &&
                chosen.matches(latest) && !latest.needsReconciliation) {
                acknowledgeOpen(token, chosen, available.instanceId, unread)
            }
        }
    }

    private fun acknowledgeOpen(token: Long, chosen: PaneSelection, instance: String, unread: String) {
        worker.execute {
            readWhenIdle {
                val state = useCase!!.state
                val chat = chosen.route as? PiPaneRoute.Chat
                if (token == epoch && selection === chosen && chosen.matches(state) && !state.needsReconciliation &&
                    chat != null && chat.snapshot?.instanceId == instance && chat.pause == null) {
                    transport.acknowledgePiUnread(chosen.endpoint, chosen.target, chosen.revision, instance, unread)
                }
            }
        }
    }

    private fun publish(token: Long, error: String? = null, connecting: Boolean = false) {
        val state = useCase!!.state.let {
            if (connecting) it.copy(status = ConnectionStatus.CONNECTING) else it
        }
        main.post {
            if (token == epoch && foreground) display(state, error)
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

    private fun updatePresentation(state: ConnectionState, error: String? = null) {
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
            error = error,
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
            projectBridge = if (wanted) projectPickerBridge(state) else null,
        )
        _bridgeStatus.value = BridgeStatus(
            endpoint = state.endpoint,
            status = state.status,
            revision = state.snapshot?.revision,
            stale = state.stale,
            failure = state.error,
            error = error,
            uncertainMessage = state.uncertainMessage,
            busy = inputBusy,
            recovering = when {
                !wanted -> true
                state.status == ConnectionStatus.CONNECTED -> false
                state.error != null && pane.selection == null -> true
                else -> _bridgeStatus.value.recovering
            },
        )
        _agentListResult.value = AgentListResult(next.state, next.error, next.busy)
        _presentation.value = next
    }

    private fun display(state: ConnectionState, error: String? = null) {
        val chosen = selection
        if (chosen != null && !chosen.terminal) {
            val chat = preview.chat
            val unavailable = !chosen.matches(state) || state.needsReconciliation
            if (unavailable || chat?.pause != null || chat?.snapshot == null) preview.commands?.invalidateRoute()
            if (!foreground || !wanted || unavailable || chat?.instanceId == null ||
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
                route = if (unavailable && foreground && chat != null) {
                    chat.unavailable().copy(snapshot = chat.snapshot?.takeIf { draft.canType })
                } else preview.route,
                draft = draft,
            )
        }
        updatePresentation(state, error)
    }
}
