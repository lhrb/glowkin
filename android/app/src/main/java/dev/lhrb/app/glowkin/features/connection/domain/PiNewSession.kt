package dev.lhrb.app.glowkin.features.connection.domain

internal enum class PiNewSessionOutcome {
    ACCEPTED, UNCERTAIN, BLOCKED, DISABLED, UNSUPPORTED, EXITED, INVALID;

    val requiresReopen: Boolean get() = this == ACCEPTED || this == UNCERTAIN
}

/** The detail read and live feed must agree on an idle, exactly empty editor. */
internal fun PiPaneRoute.Chat.emptyDraftForNewSession(draft: PiDraftView?): PiDraftBasis? {
    val chat = snapshot ?: return null
    val frame = draft?.frame ?: return null
    if (pause != null || instanceId != chat.instanceId || chat.activity != PiActivity.IDLE || chat.queued ||
        !chat.inputEnabled || chat.draft != "" || !draft.editable || draft.pending != null ||
        frame.text != "" || frame.instanceId != chat.instanceId || frame.revision != chat.draftRevision) return null
    return PiDraftBasis(frame.instanceId, frame.revision, "")
}
