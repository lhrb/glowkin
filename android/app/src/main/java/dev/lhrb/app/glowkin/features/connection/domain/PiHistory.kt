package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiHistoryNode(val id: String, val parentId: String?, val label: String)

internal enum class PiHistoryNavigationState { PENDING, SUCCEEDED, CANCELLED, UNCERTAIN }
internal data class PiHistoryNavigation(val id: String, val state: PiHistoryNavigationState)

internal data class PiHistorySnapshot(
    val revision: String,
    val currentId: String?,
    val nodes: List<PiHistoryNode>,
    val navigation: PiHistoryNavigation?,
)

internal data class PiHistoryMove(val revision: String, val nodeId: String, val summarize: Boolean, val operationId: String)

internal enum class PiHistoryNotice {
    DISABLED, UNSUPPORTED, CONFLICT, EXITED, UNAVAILABLE, INVALID, BUSY, SUCCEEDED, CANCELLED, UNCERTAIN, CHAT_UNAVAILABLE,
}

internal sealed interface PiHistoryRead {
    data class Available(val snapshot: PiHistorySnapshot) : PiHistoryRead
    data class Failed(val notice: PiHistoryNotice) : PiHistoryRead
}

internal data class PiHistory(
    val snapshot: PiHistorySnapshot? = null,
    val operationId: String? = null,
    val reading: Boolean = false,
    val notice: PiHistoryNotice? = null,
) {
    fun move(shown: PiHistorySnapshot, nodeId: String, summarize: Boolean, id: String): PiHistoryMove? =
        if (!reading && operationId == null && snapshot === shown && shown.navigation?.state != PiHistoryNavigationState.PENDING &&
            nodeId != shown.currentId && shown.nodes.any { it.id == nodeId }) PiHistoryMove(shown.revision, nodeId, summarize, id)
        else null

    /** Neither an updated tree nor a different operation is evidence that this move completed. */
    fun afterRead(read: PiHistoryRead, moreChecks: Boolean, reviewed: Boolean = false): PiHistory {
        return when (read) {
            is PiHistoryRead.Available -> {
                val fresh = read.snapshot
                val result = fresh.navigation?.takeIf { it.id == operationId }?.state
                when {
                    operationId == null -> PiHistory(snapshot = fresh)
                    result == PiHistoryNavigationState.SUCCEEDED -> PiHistory(fresh, notice = PiHistoryNotice.SUCCEEDED)
                    result == PiHistoryNavigationState.CANCELLED -> PiHistory(fresh, notice = PiHistoryNotice.CANCELLED)
                    result == PiHistoryNavigationState.UNCERTAIN || !moreChecks -> {
                        // Only an explicit recheck of a fresh tree with no pending move unlocks recovery.
                        val unresolved = operationId.takeUnless { reviewed && fresh.navigation?.state != PiHistoryNavigationState.PENDING }
                        PiHistory(fresh, unresolved, notice = PiHistoryNotice.UNCERTAIN)
                    }
                    else -> PiHistory(fresh, operationId, reading = true)
                }
            }
            is PiHistoryRead.Failed -> when {
                operationId == null || read.notice == PiHistoryNotice.EXITED -> PiHistory(notice = read.notice)
                read.notice == PiHistoryNotice.UNAVAILABLE && moreChecks -> copy(reading = true)
                else -> copy(reading = false, notice = if (read.notice == PiHistoryNotice.UNAVAILABLE)
                    PiHistoryNotice.UNCERTAIN else read.notice)
            }
        }
    }
}

/** A known pending move may be summarizing. Without evidence of admission, stop much sooner. */
internal data class PiHistoryPolling(val deadlineMillis: Long, val misses: Int = 0) {
    fun after(read: PiHistoryRead, operationId: String?, nowMillis: Long): PiHistoryPolling? {
        val navigation = (read as? PiHistoryRead.Available)?.snapshot?.navigation
        val nextMisses = if (navigation?.id == operationId && navigation?.state == PiHistoryNavigationState.PENDING) 0 else misses + 1
        return copy(misses = nextMisses).takeIf { nowMillis < deadlineMillis && nextMisses < 4 }
    }
}
