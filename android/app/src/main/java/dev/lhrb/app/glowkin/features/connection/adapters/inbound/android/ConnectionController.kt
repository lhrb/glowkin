package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dagger.Lazy
import dagger.hilt.android.scopes.ViewModelScoped
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.connection.domain.*
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject

// Each selection is distinct, even A → B → A or across foreground epochs.
internal class PaneSelection(
    val endpoint: Endpoint,
    val target: PaneTarget,
    val revision: String,
    route: PiPaneRoute = PiPaneRoute.Chat(),
    val sync: PiDraftSync = PiDraftSync(),
    val opening: Boolean = false, // Only an explicit row tap can acknowledge unread.
) {
    var readStarted = false // Worker only; a poll already in progress may read first.
    @Volatile var route = route // Written by the network lease holder.

    fun matches(state: ConnectionState): Boolean =
        state.endpoint == endpoint && state.snapshot?.revision == revision && state.canRead(target)
}

internal data class PanePreview(
    val selection: PaneSelection? = null,
    val route: PiPaneRoute? = null,
    val draft: PiDraftView? = null,
    val sending: Boolean = false,
    val sendNotice: PiSendNotice? = null,
    val sendFeedback: String? = null,
    val unsupportedSendEpoch: String? = null,
) {
    val chat: PiPaneRoute.Chat? get() = route as? PiPaneRoute.Chat

    val supportsLiveSend: Boolean get() = chat?.snapshot?.let {
        it.inputEnabled && it.sendEpoch != null && it.sendEpoch != unsupportedSendEpoch
    } == true && draft?.link == DraftLink.LIVE

    val offersSend: Boolean get() = supportsLiveSend && chat?.pause == null

    fun sendablePiDraft(state: ConnectionState): PiSendDraft? {
        if (!offersSend || state.needsReconciliation || selection?.matches(state) != true) return null
        val basis = draft?.sendable ?: return null
        val epoch = chat?.snapshot?.sendEpoch ?: return null
        return PiSendDraft(basis, epoch)
    }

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

/** Main owns draft sync; separate I/O workers keep it independent of conversation reads. */
@ViewModelScoped
internal class ConnectionController @Inject constructor(
    private val transport: HttpSnapshotTransport,
    useCaseProvider: Lazy<ConnectionUseCase>,
) {
    private var listener: ((ConnectionState, String?, Boolean, PanePreview) -> Unit)? = null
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
    private val feedWorker = Executors.newSingleThreadExecutor()
    private val editWorker = Executors.newSingleThreadExecutor()
    @Volatile private var draftFeed: HttpSnapshotTransport.DraftFeed? = null
    private var draftRetry: Runnable? = null
    private var draftTimeout: Runnable? = null
    private var sendingPane: PaneSelection? = null
    // Memory only. A return to the same chat cannot bypass review by reopening the pane.
    private val pendingSends = mutableMapOf<PiConversation, PendingSend>()
    private var seenSend: SeenSend? = null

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
        feedWorker.shutdownNow()
        editWorker.shutdownNow()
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

    fun startAgent(shown: ConnectionState, anchor: WorkspaceWindow) {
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

    fun selectPane(shown: ConnectionState, target: PaneTarget): Boolean {
        val endpoint = shown.endpoint ?: return false
        val revision = shown.snapshot?.revision ?: return false
        val chosen = PaneSelection(endpoint, target, revision, opening = true)
        val current = useCase?.state ?: return false
        if (!foreground || !wanted || !chosen.matches(shown) || !chosen.matches(current)) return false
        val token = epoch
        stopDraftFeed()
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
        stopDraftFeed()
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

    fun editPiDraft(chosen: PaneSelection, before: String, text: String) {
        val state = useCase?.state ?: return
        if (!foreground || !wanted || mutating || selection !== chosen) return
        if (!chosen.matches(state)) display(state)
        chosen.sync.edit(before, text)
        preview = preview.copy(sendFeedback = null)
        display(state)
        dispatchDraft(chosen)
    }

    fun discardDraftRecovery(chosen: PaneSelection) {
        if (selection !== chosen) return
        chosen.sync.discardRecovery()
        display(useCase!!.state)
    }

    private fun dispatchDraft(chosen: PaneSelection) {
        val feed = draftFeed ?: return
        if (selection !== chosen || mutating || !chosen.matches(useCase!!.state)) return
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
    fun sendPiDraft(chosen: PaneSelection, shown: PiSendDraft, reviewed: PiSendAttempt? = null): Boolean {
        val state = useCase?.state ?: return false
        val endpoint = state.endpoint ?: return false
        val conversation = PiConversation(endpoint, chosen.target, shown.basis.instanceId)
        val feed = draftFeed ?: return false
        if (!foreground || !wanted || mutating || selection !== chosen || preview.sendablePiDraft(state) != shown) return false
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

    fun stopTrackingSend(chosen: PaneSelection, attempt: PiSendAttempt) {
        val state = useCase?.state ?: return
        val endpoint = state.endpoint ?: return
        if (!foreground || selection !== chosen || mutating || preview.chat?.instanceId != attempt.draft.basis.instanceId) return
        val conversation = PiConversation(endpoint, chosen.target, attempt.draft.basis.instanceId)
        if (pendingSends[conversation]?.attempt !== attempt) return
        pendingSends.remove(conversation)
        display(state)
    }

    private fun invalidate(forgetPane: Boolean = false) {
        epoch++
        polling?.cancel(false)
        polling = null
        if (forgetPane) clearPane() else {
            stopDraftFeed()
            selection = selection?.let {
                it.sync.disconnect()
                val route = when (val previous = it.route) {
                    is PiPaneRoute.Chat -> previous.copy(pause = PiChatPause.UNAVAILABLE)
                    PiPaneRoute.NoStructuredChat, PiPaneRoute.Exited -> previous
                }
                PaneSelection(it.endpoint, it.target, it.revision, route, it.sync)
            }
            preview = PanePreview(selection, selection?.route, selection?.sync?.view)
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
        val result = transport.readPiChat(chosen.endpoint, chosen.target, route.instanceId,
            opening = chosen.opening && route.instanceId == null)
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
            // Keep the last displayed conversation solely for continuity, never as a draft basis.
            val shown = if (chat?.snapshot == null && chat != null && chosen.sync.view.link == DraftLink.LIVE) {
                chat.copy(snapshot = preview.chat?.snapshot)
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
        val chosen = selection
        if (chosen != null) {
            val chat = preview.chat
            val unavailable = !chosen.matches(state) || state.needsReconciliation
            if (!foreground || !wanted || unavailable || chat?.instanceId == null) {
                if (draftFeed != null || draftRetry != null) {
                    stopDraftFeed()
                    chosen.sync.disconnect()
                }
            } else {
                startDraftFeed(chosen, chat.instanceId)
            }
            preview = preview.copy(
                route = if (unavailable && foreground && chat != null) chat.unavailable() else preview.route,
                draft = chosen.sync.view,
            )
        }
        render(state, error, mutating, preview)
    }
}
