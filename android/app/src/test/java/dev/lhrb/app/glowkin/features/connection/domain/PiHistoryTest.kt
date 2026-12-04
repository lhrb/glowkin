package dev.lhrb.app.glowkin.features.connection.domain

import org.junit.Assert.*
import org.junit.Test

class PiHistoryTest {
    private val id = "a".repeat(32)
    private val other = "b".repeat(32)
    private val tree = PiHistorySnapshot("0".repeat(32), "root", listOf(
        PiHistoryNode("root", null, "Root"), PiHistoryNode("branch", "root", "Branch"),
    ), null)
    private val waiting = PiHistory(tree, operationId = id, reading = true)

    @Test fun onlyTheReviewedSnapshotAndSelectedNoncurrentPointAuthorizeAMove() {
        val history = PiHistory(tree)
        assertEquals(PiHistoryMove(tree.revision, "branch", false, id), history.move(tree, "branch", false, id))
        assertNull(history.move(tree.copy(), "branch", false, id))
        assertNull(history.move(tree, "root", false, id))
        assertNull(history.move(tree, "unknown", false, id))
        assertNull(waiting.move(tree, "branch", true, id))
        val elsewhere = snapshot(other, PiHistoryNavigationState.PENDING).snapshot
        assertNull(PiHistory(elsewhere).move(elsewhere, "root", true, id))
    }

    @Test fun onlyTheMatchingTerminalResultConfirmsOrCancels() {
        assertEquals(PiHistoryNotice.SUCCEEDED, waiting.afterRead(snapshot(id, PiHistoryNavigationState.SUCCEEDED), false).notice)
        val cancelled = waiting.afterRead(snapshot(id, PiHistoryNavigationState.CANCELLED), false)
        assertEquals(PiHistoryNotice.CANCELLED, cancelled.notice)
        assertNull(cancelled.operationId)
        val pending = waiting.afterRead(snapshot(id, PiHistoryNavigationState.PENDING), true)
        assertTrue(pending.reading)
        assertEquals(id, pending.operationId)
        // The current point changed in every response; that alone never confirms this request.
        for (different in listOf(snapshot(other, PiHistoryNavigationState.SUCCEEDED), PiHistoryRead.Available(tree.copy(currentId = "branch")))) {
            assertEquals(PiHistoryNotice.UNCERTAIN, waiting.afterRead(different, false).notice)
            assertEquals(id, waiting.afterRead(different, false).operationId)
        }
    }

    @Test fun explicitReviewReleasesUnresolvedDeliveryOnlyWithAFreshNonpendingTree() {
        val uncertain = waiting.afterRead(snapshot(id, PiHistoryNavigationState.UNCERTAIN), true)
        assertEquals(id, uncertain.operationId)
        assertFalse(uncertain.reading)
        for (read in listOf(snapshot(id, PiHistoryNavigationState.UNCERTAIN), snapshot(other, PiHistoryNavigationState.SUCCEEDED),
            PiHistoryRead.Available(tree))) {
            val reviewed = uncertain.afterRead(read, moreChecks = false, reviewed = true)
            assertNull(reviewed.operationId)
            assertEquals(PiHistoryNotice.UNCERTAIN, reviewed.notice)
            assertSame(read.snapshot, reviewed.snapshot)
        }
        for (read in listOf(snapshot(id, PiHistoryNavigationState.PENDING), snapshot(other, PiHistoryNavigationState.PENDING),
            PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE), PiHistoryRead.Failed(PiHistoryNotice.CONFLICT))) {
            val blocked = uncertain.afterRead(read, moreChecks = false, reviewed = true)
            assertEquals(id, blocked.operationId)
            blocked.snapshot?.let { assertNull(blocked.move(it, "root", false, other)) }
        }
    }

    @Test fun pollingWaitsForKnownPendingButBoundsSilenceAndTotalTime() {
        val waiting = PiHistoryPolling(deadlineMillis = 75_000)
        val unrelated = snapshot(other, PiHistoryNavigationState.PENDING)
        var polling = waiting
        repeat(3) { polling = checkNotNull(polling.after(unrelated, id, it * 1_500L)) }
        assertNull(polling.after(PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE), id, 4_500))
        val pending = snapshot(id, PiHistoryNavigationState.PENDING)
        assertEquals(waiting, polling.after(pending, id, 4_500))
        assertEquals(waiting, waiting.after(pending, id, 74_999))
        assertNull(waiting.after(pending, id, 75_000))
    }

    private fun snapshot(operationId: String, state: PiHistoryNavigationState) = PiHistoryRead.Available(
        tree.copy(currentId = "branch", navigation = PiHistoryNavigation(operationId, state)),
    )
}
