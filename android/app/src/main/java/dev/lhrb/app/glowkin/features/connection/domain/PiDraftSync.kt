package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiDraftFrame(
    val instanceId: String,
    val revision: String,
    val text: String?,
    val editable: Boolean,
    val sendable: Boolean,
)

internal enum class DraftLink { CONNECTING, LIVE, DISCONNECTED, UNSUPPORTED }

internal data class PiDraftView(
    val link: DraftLink,
    val frame: PiDraftFrame?,
    val pending: String?,
    val recovery: String?,
    val offlineText: String? = null,
) {
    val text: String? get() = pending ?: frame?.text
    val editorText: String? get() = recovery ?: text ?: offlineText
    val canType: Boolean get() = editable || when (link) {
        DraftLink.DISCONNECTED -> editorText != null
        DraftLink.LIVE -> recovery != null
        else -> false
    }
    val recoveryBasis: PiDraftBasis? get() = frame?.takeIf { recovery != null && link == DraftLink.LIVE && it.editable }
        ?.let { current -> current.text?.let { PiDraftBasis(current.instanceId, current.revision, it) } }
    val editable: Boolean get() = link == DraftLink.LIVE && frame?.editable == true && frame.text != null && recovery == null
    val sendable: PiDraftBasis? get() = frame?.takeIf { editable && pending == null && it.sendable }
        ?.let { PiDraftBasis(it.instanceId, it.revision, checkNotNull(it.text)) }
}

/** One foreground feed owns the write baseline. Recovery is never replayed automatically. */
internal class PiDraftSync {
    class Feed(val instanceId: String)

    class Flight(val basis: PiDraftBasis, val text: String, val deadline: Long) {
        var acknowledged: String? = null
    }

    private var instanceId: String? = null
    private var feed: Feed? = null
    private var link = DraftLink.CONNECTING
    private var frame: PiDraftFrame? = null
    private var pending: String? = null
    private var recovery: String? = null
    private var offlineText: String? = null
    private var flight: Flight? = null

    val view: PiDraftView get() = PiDraftView(link, frame, pending, recovery, offlineText)

    fun open(instance: String): Feed? {
        if (feed != null || (instanceId != null && instanceId != instance)) return null
        instanceId = instance
        return Feed(instance).also { feed = it }
    }

    fun receive(source: Feed, next: PiDraftFrame) {
        if (feed !== source || next.instanceId != source.instanceId) return
        link = DraftLink.LIVE
        offlineText = null
        frame = next
        settle()
    }

    fun disconnect(unsupported: Boolean = false) {
        offlineText = if (unsupported) null else frame?.takeIf { it.editable }?.text ?: offlineText
        recover()
        feed = null
        link = if (unsupported) DraftLink.UNSUPPORTED else DraftLink.DISCONNECTED
        frame = null
    }

    fun discardRecovery() { recovery = null }

    fun applyRecovery(basis: PiDraftBasis, phoneText: String): Boolean {
        if (view.recoveryBasis != basis || recovery != phoneText) return false
        recovery = null
        edit(basis.text, phoneText)
        return true
    }

    fun edit(before: String, text: String) {
        if (!isValidPiDraft(text) || before == text) return
        if (!view.editable) {
            // During an outage or review, edits stay local and never become a write.
            // Also preserve an edit that races the native editor switching to read-only.
            if (link in listOf(DraftLink.LIVE, DraftLink.DISCONNECTED) &&
                (recovery == null || before == recovery)) {
                recovery = text
            }
            return
        }
        if (before != view.text) {
            // The editor hasn't rendered a remote change yet. Do not write old-buffer text
            // using the new revision, even though that revision would pass Pi's CAS.
            pending = text
            recover()
        } else {
            pending = text.takeUnless { flight == null && text == frame?.text }
        }
    }

    fun begin(now: Long): Flight? {
        val current = frame ?: return null
        val text = pending ?: return null
        if (!view.editable || flight != null) return null
        return Flight(PiDraftBasis(current.instanceId, current.revision, checkNotNull(current.text)), text,
            now + 4_000).also { flight = it }
    }

    fun acknowledge(sent: Flight, revision: String?) {
        if (flight !== sent) return
        if (revision == null) {
            // Forget this baseline, including frames that preceded the lost/rejected response.
            disconnect()
            return
        }
        sent.acknowledged = revision
        settle()
    }

    fun expire(sent: Flight, now: Long) {
        if (flight === sent && now >= sent.deadline) disconnect()
    }

    private fun settle() {
        val sent = flight ?: return
        val current = frame ?: return
        val ack = sent.acknowledged ?: return
        when {
            current.revision == ack && current.text == sent.text -> {
                flight = null
                if (pending == current.text) pending = null
                else if (!current.editable) recover()
            }
            current.revision != sent.basis.revision -> recover()
        }
    }

    private fun recover() {
        if (pending != null) recovery = pending
        pending = null
        flight = null
    }
}
