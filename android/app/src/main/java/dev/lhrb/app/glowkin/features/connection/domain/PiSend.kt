package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiSendDraft(val basis: PiDraftBasis, val epoch: String)

internal val PiChatSnapshot.sendableDraft: PiSendDraft?
    get() {
        if (activity != PiActivity.IDLE || queued) return null
        val epoch = sendEpoch ?: return null
        val basis = editableDraft?.takeIf { it.text.isNotBlank() } ?: return null
        return PiSendDraft(basis, epoch)
    }

internal enum class PiSendOutcome { HANDED_TO_PI, INPUT_DISABLED, REJECTED, UNSUPPORTED, UNCERTAIN }

internal fun PiChatSnapshot.prepareSend(shown: PiSendDraft): PiSendAttempt? {
    if (sendableDraft != shown) return null
    // Outcome-only rows are display metadata and may disappear while the same history remains.
    val lastMessage = messages.lastOrNull { it.outcome == null || it.text.isNotEmpty() }
    return PiSendAttempt(shown, lastMessage?.id)
}

internal class PiSendAttempt(val draft: PiSendDraft, private val lastMessageId: String?) {
    val text: String get() = draft.basis.text

    fun isSeenIn(chat: PiChatSnapshot): Boolean {
        if (chat.instanceId != draft.basis.instanceId || chat.sendEpoch != draft.epoch) return false
        val firstNew = if (lastMessageId == null) 0 else {
            // A missing anchor is not evidence that the visible suffix is new.
            val index = chat.messages.indexOfFirst { it.id == lastMessageId }
            if (index == -1) return false
            index + 1
        }
        return chat.messages.subList(firstNew, chat.messages.size).any {
            it.role == ChatRole.USER && it.textComplete && it.text == text
        }
    }
}
