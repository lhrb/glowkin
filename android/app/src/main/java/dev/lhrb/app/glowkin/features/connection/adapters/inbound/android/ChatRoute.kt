package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.PiChatDetail
import dev.lhrb.app.glowkin.PiCommandFeedback
import dev.lhrb.app.glowkin.PiDraftRecovery
import dev.lhrb.app.glowkin.PiModelPicker
import dev.lhrb.app.glowkin.PiNewSessionFeedback
import dev.lhrb.app.glowkin.PiSendControls
import dev.lhrb.app.glowkin.PiStopFeedback

@Composable
internal fun ChatRoute(
    viewModel: ChatViewModel,
    selectionKey: Any,
    instanceId: String?,
    modifier: Modifier,
    onResumeInFolder: () -> Unit,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    val state = shown
    if (state.selectionKey !== selectionKey || state.instanceId != instanceId) {
        ChatStatus("Checking for Pi…", "Looking for the agent’s conversation.", modifier)
        return
    }

    val sessionFeedback: @Composable () -> Unit = {
        PiNewSessionFeedback(
            state.requestingSession, state.sessionOutcome,
            reopening = state.reopenStatus == PiChatReopen.READING,
            reopenFailed = state.reopenStatus == PiChatReopen.FAILED,
            canReopen = state.canReopen,
            onReopen = { viewModel.reopen(state) },
        )
    }
    val discardRecovery = { viewModel.discardRecovery(state) }
    val stopTracking: (() -> Unit)? = if (state.canStopTracking) ({ viewModel.stopTracking(state) }) else null
    val commandActions = state.commands?.let { viewModel.commandCallbacks(state) }
    val transcript = state.transcript
    if (transcript != null) {
        val view = LocalView.current
        PiChatDetail(
            messages = transcript.messages,
            subagents = transcript.subagents,
            draft = transcript.draft,
            canEdit = transcript.canEdit,
            notice = transcript.notice,
            pendingDraft = transcript.pendingDraft,
            syncingDraft = transcript.settingModel,
            waitForDraftOnSend = { viewModel.waitForDraftOnSend(state) },
            draftRecovery = state.draftRecovery,
            onDiscardDraftRecovery = discardRecovery,
            draftOffline = transcript.draftOffline,
            recoveryBasis = transcript.recoveryBasis,
            onApplyRecovery = { basis, text -> viewModel.applyRecovery(state, basis, text) },
            currentDraftText = { viewModel.currentDraftText(state) },
            queued = transcript.queued,
            activity = transcript.activity,
            work = transcript.work,
            onStop = if (state.stop.run != null && state.stop.enabled) ({ viewModel.stop(state) }) else null,
            stop = state.stop,
            model = transcript.model,
            modelPicker = if (transcript.modelPickerLive || transcript.modelPicker != null) {
                {
                    DisposableEffect(selectionKey) {
                        onDispose { viewModel.closeModelPicker(state) }
                    }
                    PiModelPicker(
                        picker = transcript.modelPicker,
                        modelLabel = transcript.model,
                        live = transcript.modelPickerLive,
                        canChoose = transcript.canChooseModel,
                        onOpen = {
                            SoftwareKeyboardControllerCompat(view).hide()
                            viewModel.openModelPicker(state)
                        },
                        onChoose = { revision, choice -> viewModel.chooseModel(state, revision, choice) },
                        onClose = { viewModel.closeModelPicker(state) },
                    )
                }
            } else null,
            toolRuns = transcript.toolRuns,
            onDraftChange = { before, text -> viewModel.editDraft(state, before, text) },
            modifier = modifier,
            offersSend = transcript.offersSend,
            sendDraft = transcript.sendText,
            sending = state.sending,
            sendNotice = state.sendNotice,
            sendFeedback = transcript.sendFeedback,
            onSend = if (transcript.sendable != null) ({ viewModel.send(state) }) else null,
            onStopTrackingSend = stopTracking,
            commandState = state.commands,
            commandActions = commandActions,
            commandSendReady = transcript.commandSendReady,
            showNewSession = transcript.showNewSession,
            onNewSession = if (transcript.newSessionDraft != null) ({ viewModel.newSession(state) }) else null,
            onResumeInFolder = onResumeInFolder,
            sessionActionsLocked = state.sessionActionsLocked,
            sessionFeedback = sessionFeedback,
        )
    } else if (state.sessionActionsLocked) {
        Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            sessionFeedback()
        }
    } else if (state.status != null) {
        ChatStatus(state.status.title, state.status.detail, modifier) {
            sessionFeedback()
            PiStopFeedback(state.stop)
            state.draftRecovery?.let { PiDraftRecovery(it, discardRecovery) }
            val commands = state.commands
            if (commands != null && commandActions != null) {
                PiCommandFeedback(commands, commandActions.reviewedChat)
                commands.text?.takeIf { it.isNotEmpty() }?.let {
                    Text("Phone-only command input", style = MaterialTheme.typography.bodySmall)
                    SelectionContainer(Modifier.heightIn(max = 96.dp).verticalScroll(rememberScrollState())) { Text(it) }
                }
            }
            PiSendControls(
                sending = state.sending,
                notice = state.sendNotice,
                feedback = null,
                draft = null,
                onSend = null,
                onStopTracking = stopTracking,
            )
        }
    }
}

@Composable
internal fun ChatStatus(
    title: String,
    detail: String,
    modifier: Modifier,
    recovery: @Composable () -> Unit = {},
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(detail, style = MaterialTheme.typography.bodyMedium)
        recovery()
    }
}
