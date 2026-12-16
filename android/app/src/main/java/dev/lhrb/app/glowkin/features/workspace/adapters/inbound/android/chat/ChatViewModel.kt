package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PanePreview
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PaneSelection
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiChatReopen
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiModelPickerView
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiSendNotice
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiStopView
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.WorkspacePresentation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.closePaneMessage
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

// The retained adapter executes existing use cases and owns delivery and foreground I/O.
internal interface ChatActions {
    val presentation: StateFlow<WorkspacePresentation>
    fun closePane(target: ClosePaneTarget, chosen: PaneSelection?)
    fun discardDraftRecovery(chosen: PaneSelection)
    fun applyDraftRecovery(chosen: PaneSelection, basis: PiDraftBasis, phoneText: String)
    fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt)
    fun stopPiRun(chosen: PaneSelection, shown: PiStopRun)
    fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt? = null): Boolean
    fun editPiDraft(chosen: PaneSelection, before: String, text: String)
    fun newPiSession(chosen: PaneSelection, shown: PiDraftBasis): Boolean
    fun reopenPiChat(chosen: PaneSelection): Boolean
    fun openPiModelPicker(chosen: PaneSelection)
    fun closePiModelPicker(chosen: PaneSelection)
    fun choosePiModelSetting(chosen: PaneSelection, revision: String, choice: PiModelChoice)
}

internal data class ChatUiState(
    val selectionKey: Any?,
    val instanceId: String?,
    val header: ChatHeaderUi,
    val status: ChatStatusUi?,
    val transcript: ChatTranscriptUi?,
    val draftRecovery: String?,
    val sending: Boolean,
    val sendNotice: PiSendNotice?,
    val canStopTracking: Boolean,
    val stop: PiStopView,
    val commands: PiCommandComposer.View?,
    val requestingSession: Boolean,
    val sessionOutcome: PiNewSessionOutcome?,
    val reopenStatus: PiChatReopen?,
    val canReopen: Boolean,
    val sessionActionsLocked: Boolean,
)

private const val DefaultChatTitle = "Pi conversation"

internal data class ChatHeaderUi(
    val title: String = DefaultChatTitle,
    val closeTarget: ClosePaneTarget? = null,
    val closeBusy: Boolean = false,
    val closeNotice: String? = null,
) {
    fun canConfirmClose(target: ClosePaneTarget): Boolean =
        !closeBusy && closeTarget == target && target.impact != ClosePaneImpact.FINAL_PANE
}

internal data class ChatStatusUi(val title: String, val detail: String)

internal data class ChatTranscriptUi(
    val messages: List<PiChatMessage>,
    val subagents: List<String>?,
    val draft: String?,
    val canEdit: Boolean,
    val draftOffline: Boolean,
    val recoveryBasis: PiDraftBasis?,
    val notice: String?,
    val pendingDraft: Boolean,
    val settingModel: Boolean,
    val queued: Boolean,
    val activity: PiActivity?,
    val work: PiChatWork?,
    val model: String?,
    val toolRuns: List<PiToolRun>,
    val offersSend: Boolean,
    val sendText: String?,
    val sendFeedback: String?,
    val sendable: PiSendDraft?,
    val modelPicker: PiModelPickerView?,
    val modelPickerLive: Boolean,
    val canChooseModel: Boolean,
    val commandSendReady: Boolean,
    val showNewSession: Boolean,
    val newSessionDraft: PiDraftBasis?,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatViewModel(private val actions: ChatActions) : ViewModel() {
    private var sourceMessages = emptyList<ChatMessage>()
    private var chatMessages = emptyList<PiChatMessage>()

    val uiState: StateFlow<ChatUiState> = actions.presentation.flatMapLatest { result ->
        val commands = result.pane.commands
        if (commands == null) flowOf(toUiState(result, null)) else commands.state.map { toUiState(result, it) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, actions.presentation.value.let { toUiState(it, it.pane.commands?.view) })

    private fun toUiState(result: WorkspacePresentation, commands: PiCommandComposer.View?): ChatUiState {
        val messages = result.pane.chat?.snapshot?.messages.orEmpty()
        // Draft and command edits usually leave the transcript unchanged.
        if (messages != sourceMessages) {
            sourceMessages = messages
            chatMessages = messages.map { message ->
                val role = when (message.role) {
                    ChatRole.USER -> PiChatRole.USER
                    ChatRole.ASSISTANT -> PiChatRole.ASSISTANT
                    ChatRole.TOOL -> PiChatRole.TOOL
                }
                PiChatMessage(message.id, role, message.text, message.tool, message.toolState, message.outcome)
            }
        }
        return result.toChatUiState(commands, chatMessages)
    }

    private fun current(shown: ChatUiState): WorkspacePresentation? = actions.presentation.value.takeIf {
        val chosen = it.pane.selection
        chosen != null && !chosen.terminal && chosen.uiKey === shown.selectionKey && it.pane.chat?.instanceId == shown.instanceId
    }

    private inline fun withSelection(shown: ChatUiState, action: (PaneSelection) -> Unit) {
        current(shown)?.pane?.selection?.let(action)
    }

    fun close(shown: ChatUiState, target: ClosePaneTarget) {
        // Confirmation may outlive the displayed availability, even before Compose receives it.
        val current = current(shown) ?: return
        val chosen = current.pane.selection ?: return
        if (shown.header.canConfirmClose(target) && current.toChatHeaderUi().canConfirmClose(target)) {
            actions.closePane(target, chosen)
        }
    }

    fun editDraft(shown: ChatUiState, before: String, text: String) = withSelection(shown) { actions.editPiDraft(it, before, text) }

    // The IME can edit before the collected UI state renders. Reconcile from the retained
    // state, not an older Compose frame, so an accepted edit doesn't reset composition.
    fun currentDraftText(shown: ChatUiState): String? = current(shown)?.pane?.let { pane ->
        if (pane.commands?.view?.blocksChatSend == true) null else pane.editorDraftText
    }

    fun discardRecovery(shown: ChatUiState) = withSelection(shown, actions::discardDraftRecovery)
    fun applyRecovery(shown: ChatUiState, basis: PiDraftBasis, phoneText: String) = withSelection(shown) {
        actions.applyDraftRecovery(it, basis, phoneText)
    }
    fun openModelPicker(shown: ChatUiState) = withSelection(shown, actions::openPiModelPicker)

    // Disposal closes the picker for this selection even if its instance has just exited.
    fun closeModelPicker(shown: ChatUiState) {
        actions.presentation.value.pane.selection?.takeIf { it.uiKey === shown.selectionKey }?.let(actions::closePiModelPicker)
    }

    fun chooseModel(shown: ChatUiState, revision: String, choice: PiModelChoice) =
        withSelection(shown) { actions.choosePiModelSetting(it, revision, choice) }

    fun stop(shown: ChatUiState) = withSelection(shown) { chosen ->
        shown.stop.run?.takeIf { shown.stop.enabled }?.let { actions.stopPiRun(chosen, it) }
    }

    fun stopTracking(shown: ChatUiState) = withSelection(shown) { chosen ->
        shown.reviewedSend?.takeIf { shown.canStopTracking }?.let { actions.stopTrackingSend(chosen, it) }
    }

    fun send(shown: ChatUiState): Boolean {
        val chosen = current(shown)?.pane?.selection ?: return false
        val draft = shown.transcript?.sendable ?: return false
        return actions.sendPiDraft(chosen, draft, shown.reviewedSend)
    }

    fun newSession(shown: ChatUiState): Boolean {
        val chosen = current(shown)?.pane?.selection ?: return false
        val draft = shown.transcript?.newSessionDraft ?: return false
        return actions.newPiSession(chosen, draft)
    }

    fun reopen(shown: ChatUiState) = withSelection(shown) { if (shown.canReopen) actions.reopenPiChat(it) }

    // A native edit can publish a pending draft before the next Compose frame.
    fun waitForDraftOnSend(shown: ChatUiState): Boolean = current(shown)?.let { it.pane.waitingToSendDraft(it.state, it.busy) } == true

    fun commandCallbacks(shown: ChatUiState): PiCommandCallbacks {
        fun commands() = current(shown)?.pane?.commands
        return PiCommandCallbacks(
            edit = { before, text, wasLocal -> commands()?.edit(before, text, wasLocal) ?: true },
            browse = { commands()?.browse() },
            refresh = { commands()?.refresh() },
            closePicker = { commands()?.closePicker() },
            select = { commands()?.select(it) == true },
            removeCommand = { commands()?.removeCommand() },
            send = { commands()?.send() == true },
            reviewedChat = { commands()?.reviewedChat() },
            blocksChatSendNow = { commands()?.view?.blocksChatSend ?: true },
        )
    }
}

private val ChatUiState.reviewedSend get() = (sendNotice as? PiSendNotice.Unconfirmed)?.attempt

private fun WorkspacePresentation.toChatUiState(
    commands: PiCommandComposer.View?,
    messages: List<PiChatMessage>,
): ChatUiState {
    val chosen = pane.selection
    val chat = pane.chat
    val snapshot = chat?.snapshot
    val live = snapshot?.takeIf { chat?.pause == null }
    val reviewed = (pane.sendNotice as? PiSendNotice.Unconfirmed)?.attempt
    val modelSettingsTarget = pane.modelSettingsTarget(state)
    val offersSend = pane.offersComposerSend
    val transcript = if (chat != null && snapshot != null) {
        ChatTranscriptUi(
            messages = messages,
            subagents = live?.subagents,
            draft = pane.editorDraftText,
            canEdit = pane.draft?.canType == true && !busy,
            draftOffline = pane.draft?.let { it.link == DraftLink.DISCONNECTED && it.canType } == true,
            recoveryBasis = pane.draft?.recoveryBasis?.takeIf { !busy && pane.liveWorkspaceTarget(state) != null },
            notice = when (pane.draft?.link) {
                DraftLink.UNSUPPORTED -> chat.notice ?: "Live draft unavailable. Update the PC bridge and Pi extension."
                DraftLink.DISCONNECTED -> chat.notice ?: "Draft sync disconnected. Checking the same Pi draft…"
                DraftLink.CONNECTING -> when (snapshot.activity) {
                    PiActivity.RESPOND_ON_PC, PiActivity.COMPACTING -> chat.notice
                    else -> "Connecting draft sync…"
                }
                DraftLink.LIVE, null -> chat.notice
            },
            pendingDraft = pane.syncingDraft,
            settingModel = pane.settingModel,
            queued = snapshot.queued,
            activity = live?.activity,
            work = live?.work,
            model = live?.model,
            toolRuns = live?.toolRuns.orEmpty(),
            offersSend = offersSend,
            sendText = pane.draft?.frame?.text?.takeIf { pane.draft.link == DraftLink.LIVE && chat.pause == null },
            sendFeedback = pane.sendFeedback ?: "Send available when Pi is idle."
                .takeIf { offersSend && (snapshot.activity == PiActivity.WORKING || snapshot.queued) },
            sendable = pane.sendablePiDraft(state)?.takeIf { draft ->
                chosen != null && !busy && pane.sendNotice != PiSendNotice.HandedToPi &&
                    (reviewed == null || draft.basis.text == reviewed.text)
            },
            modelPicker = pane.modelPicker,
            modelPickerLive = modelSettingsTarget != null,
            canChooseModel = !busy && snapshot.canChangeModelSettings && !pane.syncingDraft &&
                !pane.stop.pending && pane.sendNotice != PiSendNotice.HandedToPi,
            commandSendReady = chosen?.matches(state) == true && !state.needsReconciliation &&
                !busy && !pane.syncingDraft && live?.inputEnabled == true && live.activity == PiActivity.IDLE && !live.queued,
            showNewSession = live != null,
            newSessionDraft = pane.newSessionDraft(state, busy),
        )
    } else null
    return ChatUiState(
        selectionKey = chosen?.uiKey,
        instanceId = chat?.instanceId,
        header = toChatHeaderUi(),
        status = if (transcript == null && !pane.sessionActionsLocked) chatStatus(pane.route, state.error) else null,
        transcript = transcript,
        draftRecovery = pane.draft?.recovery,
        sending = pane.sending,
        sendNotice = pane.sendNotice,
        canStopTracking = chosen != null && reviewed != null && !busy,
        stop = pane.stop,
        commands = commands,
        requestingSession = pane.requestingSession,
        sessionOutcome = pane.newSessionOutcome,
        reopenStatus = pane.chatReopen,
        canReopen = !busy && chosen?.reopenRevision(state) != null,
        sessionActionsLocked = pane.sessionActionsLocked,
    )
}

private fun WorkspacePresentation.toChatHeaderUi(): ChatHeaderUi {
    val chosen = pane.selection?.takeUnless { it.terminal } ?: return ChatHeaderUi()
    val snapshot = state.snapshot?.takeIf { state.endpoint == chosen.endpoint && it.revision == chosen.revision }
    val title = (snapshot?.workspace as? Workspace.Ready)?.findPane(chosen.target)?.name
    val close = state.feedback.closePaneResult?.target
    val instance = pane.chat?.instanceId
    val showCloseNotice = close != null && close.endpoint == chosen.endpoint && close.pane == chosen.target &&
        close.bridgeRevision == chosen.revision && (instance == null || close.instanceId == instance)
    return ChatHeaderUi(
        title = title ?: DefaultChatTitle,
        closeTarget = pane.chatCloseTarget(state),
        closeBusy = busy || pane.chatCloseBusy,
        closeNotice = state.closePaneMessage.takeIf { showCloseNotice },
    )
}

private fun chatStatus(route: PiPaneRoute?, error: ConnectionError?): ChatStatusUi = when (route) {
    PiPaneRoute.NoStructuredChat -> ChatStatusUi("No structured chat",
        "Start Pi with the pi-chat extension on the PC. If it is already loaded, update the PC bridge. Go back and select the agent again.")
    PiPaneRoute.Exited -> ChatStatusUi("Pi exited", "This conversation has ended. Go back to choose an agent.")
    else -> when ((route as? PiPaneRoute.Chat)?.pause) {
        PiChatPause.UNCERTAIN -> ChatStatusUi("Draft update uncertain", "Check the draft on the PC. Waiting for a fresh Pi read.")
        PiChatPause.UNAVAILABLE -> ChatStatusUi("Pi conversation unavailable", when (error) {
            ConnectionError.UNREACHABLE -> "Cannot reach the PC bridge. Check Connection or go back to choose an agent."
            ConnectionError.PROTOCOL -> "Check or update the PC bridge in Connection, or go back to choose an agent."
            null -> "Check Pi and the bridge on the PC, or go back to choose an agent."
        })
        else -> ChatStatusUi("Checking for Pi…", "Looking for the agent’s conversation.")
    }
}

private val PanePreview.editorDraftText: String?
    get() = draft?.editorText ?: chat?.snapshot?.draft?.takeUnless { draft?.link == DraftLink.LIVE }

private val PanePreview.syncingDraft: Boolean
    get() = draft?.pending != null || chat?.pause == PiChatPause.SYNCING

// Keep the affordance during sync without offering a real send or resend.
private val PanePreview.offersComposerSend: Boolean
    get() = offersSend || (chat?.pause == PiChatPause.SYNCING && supportsLiveSend)

private fun PanePreview.waitingToSendDraft(state: WorkspaceState, mutating: Boolean): Boolean {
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
