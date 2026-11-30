package dev.lhrb.app.glowkin.features.connection

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.endpoint.SharedPreferencesEndpointStore
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.connection.domain.*
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

// Each selection is distinct, even A → B → A or across foreground epochs.
internal class PaneSelection(
    val endpoint: Endpoint,
    val target: PaneTarget,
    val revision: String,
    route: PiPaneRoute = PiPaneRoute.Chat(),
) {
    var readStarted = false // Worker only; a poll already in progress may read first.
    @Volatile var route = route // Written by the network lease holder.

    fun matches(state: ConnectionState): Boolean =
        state.endpoint == endpoint && state.snapshot?.revision == revision && state.canRead(target)
}

internal data class PanePreview(
    val selection: PaneSelection? = null,
    val route: PiPaneRoute? = null,
    val draftFeedback: String? = null,
    val draftEdit: PiDraftEdit? = null,
    val sending: Boolean = false,
    val sendNotice: PiSendNotice? = null,
    val sendFeedback: String? = null,
    val unsupportedSendEpoch: String? = null,
) {
    val chat: PiPaneRoute.Chat? get() = route as? PiPaneRoute.Chat

    fun editablePiDraft(state: ConnectionState): PiDraftPermit? =
        chat?.editableDraft?.takeIf { !state.needsReconciliation && selection?.matches(state) == true }

    val offersSend: Boolean get() = chat?.snapshot?.let {
        it.inputEnabled && it.sendEpoch != null && it.sendEpoch != unsupportedSendEpoch
    } == true

    fun sendablePiDraft(state: ConnectionState): PiSendDraft? =
        chat?.snapshot?.sendableDraft?.takeIf { offersSend && draftEdit == null && editablePiDraft(state) != null }
}

internal sealed interface PiSendNotice {
    data object HandedToPi : PiSendNotice
    data object SeenInChat : PiSendNotice
    data class Unconfirmed(val attempt: PiSendAttempt) : PiSendNotice
}

private data class PiConversation(val endpoint: Endpoint, val target: PaneTarget, val instanceId: String)
private data class SeenSend(val conversation: PiConversation, val epoch: String)
private class PendingSend(val attempt: PiSendAttempt, val handoffDeadline: Long?) {
    fun notice(): PiSendNotice = if (handoffDeadline != null && SystemClock.elapsedRealtime() < handoffDeadline) {
        PiSendNotice.HandedToPi
    } else PiSendNotice.Unconfirmed(attempt)
}

// Rotation must not start a second worker or forget an outstanding delivery. No view is retained.
internal class ConnectionViewModel(application: Application) : AndroidViewModel(application) {
    val connection = ConnectionModule(application)
    override fun onCleared() { connection.close() }
}

/** One worker serializes persistence and HTTP. Epochs discard obsolete lifecycle/UI deliveries. */
internal class ConnectionModule(context: Context) {
    private var listener: ((ConnectionState, String?, Boolean, PanePreview) -> Unit)? = null
    private val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var useCase: ConnectionUseCase? = null
    @Volatile private var epoch = 0L
    private var polling: ScheduledFuture<*>? = null
    private var foreground = false
    private var wanted = true
    private var mutating = false
    // A mutation reserves the idle HTTP worker before handing it any input. Reads try the same
    // reservation on the worker, so even already scheduled reads cannot jump ahead of it.
    private val network = Semaphore(1)
    @Volatile private var selection: PaneSelection? = null
    private var preview = PanePreview()
    private var draftDispatch: Runnable? = null
    private var sendingPane: PaneSelection? = null
    // Memory only. A return to the same chat cannot bypass review by reopening the pane.
    private val pendingSends = mutableMapOf<PiConversation, PendingSend>()
    private var seenSend: SeenSend? = null
    private val transport = HttpSnapshotTransport()

    init {
        worker.execute {
            useCase = ConnectionUseCase(SharedPreferencesEndpointStore(preferences), transport)
        }
    }

    fun attachActivity() {
        wanted = true
        clearPane()
    }

    fun start(render: (ConnectionState, String?, Boolean, PanePreview) -> Unit) {
        listener = render
        foreground = true
        schedule()
    }

    fun stop() {
        foreground = false
        invalidate()
        listener = null
    }

    fun close() {
        stop()
        worker.shutdownNow()
    }

    fun disconnect() {
        wanted = false
        invalidate(forgetPane = true)
    }

    fun retry() {
        wanted = true
        schedule()
    }

    fun replace(host: String, port: Int) {
        // Validate before disturbing the currently configured connection.
        val endpoint = Endpoint.parse(host, port)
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

    fun selectPane(shown: ConnectionState, target: PaneTarget): Boolean {
        val endpoint = shown.endpoint ?: return false
        val revision = shown.snapshot?.revision ?: return false
        val chosen = PaneSelection(endpoint, target, revision)
        val current = useCase?.state ?: return false
        if (!foreground || !wanted || !chosen.matches(shown) || !chosen.matches(current)) return false
        val token = epoch
        selection = chosen
        preview = PanePreview(chosen, chosen.route)
        render(shown, null, mutating, preview)
        worker.execute {
            readWhenIdle {
                if (!chosen.readStarted) readPreview(token, useCase!!.state, chosen)
            }
        }
        return true
    }

    fun clearPane() {
        cancelDraftDispatch()
        selection = null
        preview = PanePreview()
    }

    private fun cancelDraftDispatch() {
        draftDispatch?.let(main::removeCallbacks)
        draftDispatch = null
    }

    fun editPiDraft(chosen: PaneSelection, shownPermit: PiDraftPermit, text: String) {
        val state = useCase?.state ?: return
        if (!foreground || !wanted || mutating || selection !== chosen ||
            preview.editablePiDraft(state) !== shownPermit ||
            (chosen.route as? PiPaneRoute.Chat)?.editableDraft !== shownPermit || !isValidPiDraft(text)) return
        cancelDraftDispatch()
        val edit = PiDraftEdit(shownPermit, text).takeIf { it.text != it.basis.text }
        preview = preview.copy(draftEdit = edit, draftFeedback = null, sendFeedback = null)
        render(state, null, false, preview)
        if (edit != null) {
            val task = Runnable {
                draftDispatch = null
                commitPiDraft(chosen, edit)
            }
            draftDispatch = task
            main.postDelayed(task, 300)
        }
    }

    private fun commitPiDraft(chosen: PaneSelection, edit: PiDraftEdit) {
        if (selection !== chosen || preview.draftEdit !== edit) return
        val accepted = dispatchDraft(chosen, prepare = {
            val latest = chosen.route as? PiPaneRoute.Chat
            val fresh = useCase!!.state
            if (latest?.accepts(edit) != true || !chosen.matches(fresh) || fresh.needsReconciliation) false
            else {
                val syncing = latest.copy(pause = PiChatPause.SYNCING)
                chosen.route = syncing
                preview = preview.copy(route = syncing)
                true
            }
        }) { fresh ->
            if (selection !== chosen || !chosen.matches(fresh)) {
                ChangeOutcome.NOT_CONNECTED
            } else transport.editPiDraft(chosen.endpoint, chosen.target, chosen.revision, edit)
        }
        if (!accepted) {
            preview = preview.copy(draftEdit = null, draftFeedback = "Draft not updated. Check the current PC draft.")
            display(useCase!!.state)
        }
    }

    fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt? = null) {
        val state = useCase?.state ?: return
        val endpoint = state.endpoint ?: return
        val conversation = PiConversation(endpoint, chosen.target, shown.basis.instanceId)
        if (!foreground || !wanted || mutating || selection !== chosen || preview.sendablePiDraft(state) != shown) return
        when (val notice = pendingSends[conversation]?.notice()) {
            PiSendNotice.HandedToPi -> return
            is PiSendNotice.Unconfirmed -> if (notice.attempt !== reviewed || reviewed.text != shown.basis.text) return
            else -> if (reviewed != null) return
        }
        if (!network.tryAcquire()) {
            preview = preview.copy(sendFeedback = "Bridge is busy. Try again.")
            display(state)
            return
        }
        val token = epoch
        mutating = true
        sendingPane = chosen
        preview = preview.copy(sendFeedback = null)
        display(state)
        worker.execute {
            fun canStillSend(): Boolean {
                val latest = useCase!!.state
                return token == epoch && selection === chosen && chosen.matches(latest) &&
                    !latest.needsReconciliation
            }
            var attempt: PiSendAttempt? = null
            var outcome: PiSendOutcome? = null
            var feedback = "Send not attempted. Review the current PC draft and try again."
            try {
                val route = chosen.route as? PiPaneRoute.Chat
                if (canStillSend() && route?.pause == null && route?.snapshot?.sendableDraft == shown) {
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
    }

    fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt) {
        val state = useCase?.state ?: return
        val endpoint = state.endpoint ?: return
        if (!foreground || selection !== chosen || mutating || preview.chat?.instanceId != attempt.draft.basis.instanceId) return
        val conversation = PiConversation(endpoint, chosen.target, attempt.draft.basis.instanceId)
        if (pendingSends[conversation]?.attempt !== attempt) return
        pendingSends.remove(conversation)
        display(state)
    }

    private fun dispatchDraft(
        chosen: PaneSelection,
        prepare: () -> Boolean,
        send: (ConnectionState) -> ChangeOutcome,
    ): Boolean {
        if (!foreground || !wanted || mutating || !network.tryAcquire()) return false
        if (!prepare()) {
            network.release()
            return false
        }
        val token = epoch
        val connection = useCase!!
        mutating = true
        preview = preview.copy(draftFeedback = null)
        render(connection.state, null, true, preview)
        worker.execute {
            val outcome = try {
                connection.attemptChange {
                    if (token != epoch) ChangeOutcome.NOT_CONNECTED else send(connection.state)
                }.also { outcome ->
                    val chat = chosen.route as? PiPaneRoute.Chat
                    if (chat != null) chosen.route = chat.afterWrite(outcome)
                }
            } finally {
                network.release()
            }
            val after = connection.state
            main.post {
                mutating = false
                if (token == epoch && selection === chosen) showDraftOutcome(outcome)
                if (foreground) display(if (token == epoch) after else connection.state)
                if (token == epoch && selection === chosen) {
                    // Read the exact Pi instance anew; a workspace snapshot alone cannot unlock draft edits.
                    worker.execute { refresh(token) }
                }
            }
        }
        return true
    }

    private fun showDraftOutcome(outcome: ChangeOutcome) {
        val chat = preview.chat ?: return
        preview = preview.copy(route = chat.afterWrite(outcome),
            draftEdit = preview.draftEdit.takeIf { outcome == ChangeOutcome.APPLIED })
    }

    private fun invalidate(forgetPane: Boolean = false) {
        epoch++
        polling?.cancel(false)
        polling = null
        if (forgetPane) clearPane() else {
            cancelDraftDispatch()
            selection = selection?.let {
                val route = when (val previous = it.route) {
                    is PiPaneRoute.Chat -> PiPaneRoute.Chat(previous.instanceId, pause = previous.pause)
                    PiPaneRoute.NoStructuredChat, PiPaneRoute.Exited -> previous
                }
                PaneSelection(it.endpoint, it.target, it.revision, route)
            }
            preview = PanePreview(selection, selection?.route)
        }
        useCase?.let {
            it.disconnect() // No I/O; invalidates even a currently blocked HTTP response.
            render(it.state, null, mutating, preview)
        }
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
        selection?.let { readPreview(token, connection.state, it) }
    }

    private fun readPreview(token: Long, state: ConnectionState, chosen: PaneSelection) {
        if (token != epoch || selection !== chosen) return
        val route = chosen.route as? PiPaneRoute.Chat ?: return
        if (!chosen.matches(state)) {
            chosen.route = route.unavailable()
            return
        }
        chosen.readStarted = true
        val result = transport.readPiChat(chosen.endpoint, chosen.target, route.instanceId)
        applyChatRead(token, state, chosen, route, result)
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
            val chat = next as? PiPaneRoute.Chat
            val available = chat?.snapshot
            // Only a later read bound to this exact instance is evidence of appearance.
            if (available != null && route.instanceId == available.instanceId) {
                val conversation = PiConversation(chosen.endpoint, chosen.target, available.instanceId)
                val attempt = pendingSends[conversation]?.attempt
                if (attempt?.isSeenIn(available) == true) {
                    pendingSends.remove(conversation)
                    seenSend = SeenSend(conversation, attempt.draft.epoch)
                }
            }
            val previous = preview.draftEdit
            val pending = if (chat == null) null else previous?.takeIf(chat::accepts)
            if (pending == null) cancelDraftDispatch()
            val feedback = if (previous != null && pending == null && chat?.editableDraft != null &&
                preview.chat?.pause != PiChatPause.SYNCING) {
                "Phone edits were discarded. Review the current PC draft."
            } else null
            preview = preview.copy(route = next, draftEdit = pending, draftFeedback = feedback)
            render(state, null, mutating, preview)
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

    private fun render(state: ConnectionState, error: String?, busy: Boolean, pane: PanePreview) {
        val conversation = pane.chat?.instanceId?.let { instance ->
            pane.selection?.let { chosen -> PiConversation(chosen.endpoint, chosen.target, instance) }
        }
        val sendNotice = pendingSends[conversation]?.notice() ?: PiSendNotice.SeenInChat.takeIf {
            conversation != null && seenSend?.conversation == conversation && seenSend?.epoch == pane.chat?.snapshot?.sendEpoch
        }
        listener?.invoke(state, error, busy, pane.copy(sending = pane.selection != null && pane.selection === sendingPane,
            sendNotice = sendNotice))
    }

    private fun display(state: ConnectionState, error: String? = null) {
        val chat = preview.chat
        if (chat != null && (preview.selection?.matches(state) != true || state.needsReconciliation)) {
            cancelDraftDispatch()
            val paused = if (state.needsReconciliation) PiPaneRoute.Chat(chat.instanceId, pause = PiChatPause.UNCERTAIN)
                else chat.unavailable()
            preview = preview.copy(route = paused, draftEdit = null)
        }
        render(state, error, mutating, preview)
    }
}
