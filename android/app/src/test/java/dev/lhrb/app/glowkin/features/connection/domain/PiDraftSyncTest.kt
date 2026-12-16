package dev.lhrb.app.glowkin.features.connection.domain

import org.junit.Assert.*
import org.junit.Test

class PiDraftSyncTest {
    private val sync = PiDraftSync()
    private val feed = checkNotNull(sync.open("pi"))
    private var time = 0L

    private fun frame(revision: String, text: String?, instance: String = "pi", editable: Boolean = text != null) =
        PiDraftFrame(instance, revision, text, editable, editable && text?.isNotBlank() == true)

    private fun receive(revision: String, text: String?) = sync.receive(feed, frame(revision, text))

    @Test fun continuousInputCoalescesWithoutWaitingForQuietAndDoesNotSubmit() {
        receive("0", "")
        var pc = ""
        var local = ""
        var writes = 0
        var flight: PiDraftSync.Flight? = null
        for (i in 1..40) {
            time += 12
            sync.edit(local, "$local+")
            local += "+"
            if (i % 3 == 0) flight?.let { sent ->
                pc = sent.text
                val revision = "ack-$i"
                sync.acknowledge(sent, revision)
                // The old baseline may still be the last stream frame when HTTP replies.
                assertEquals(local, sync.view.text)
                assertNull(sync.view.sendable)
                assertNull(sync.begin(time))
                receive(revision, pc)
                assertEquals(local, sync.view.text)
                assertNull(sync.view.recovery)
                flight = null
            }
            sync.begin(time)?.let { next ->
                assertNull(flight)
                assertEquals(pc, next.basis.text)
                flight = next
                writes++
            }
        }
        assertTrue("writes occur during continuous typing", writes in 10..20)
        val older = checkNotNull(flight)
        receive("last-older", older.text) // Echo before HTTP response.
        assertEquals(local, sync.view.text)
        sync.acknowledge(older, "last-older")
        val last = checkNotNull(sync.begin(time))
        assertEquals(local, last.text)
        sync.acknowledge(last, "last")
        receive("last", local)
        assertEquals(PiDraftBasis("pi", "last", local), sync.view.sendable)
        assertNull(sync.begin(time))
    }

    @Test fun staleNativeBufferCannotOverwriteANewerRemoteDraft() {
        receive("1", "old")
        receive("2", "PC paste")
        sync.edit("old", "old+")
        assertEquals("PC paste", sync.view.text)
        assertEquals("old+", sync.view.recovery)
        assertFalse(sync.view.editable)
        assertNull(sync.begin(time))
        sync.discardRecovery()
        sync.edit("PC paste", "PC paste+")
        assertEquals("2", sync.begin(time)?.basis?.revision)
    }

    @Test fun conflictKeepsLatestPhoneTextAndRequiresFreshSameInstanceBeforeAnotherEdit() {
        receive("1", "pc")
        sync.edit("pc", "pc-a")
        val old = checkNotNull(sync.begin(time))
        sync.edit("pc-a", "pc-ab")
        receive("2", "PC changed")
        sync.acknowledge(old, null)
        assertEquals(DraftLink.DISCONNECTED, sync.view.link)
        assertEquals("pc-ab", sync.view.recovery)
        assertNull(sync.begin(time))
        assertNull(sync.open("replacement"))
        val fresh = checkNotNull(sync.open("pi"))
        receive("old-feed", "stale")
        sync.receive(fresh, frame("restart", "wrong pane", instance = "replacement"))
        assertFalse(sync.view.editable)
        sync.receive(fresh, frame("3", "PC after reconnect"))
        assertEquals("PC after reconnect", sync.view.text)
        assertNull(sync.begin(time))
        sync.discardRecovery()
        sync.edit("PC after reconnect", "manual retry")
        val current = checkNotNull(sync.begin(time))
        sync.acknowledge(old, "late") // Can't acknowledge the replacement flight.
        assertEquals("3", current.basis.revision)
        assertEquals("manual retry", sync.view.pending)
        assertNull(sync.begin(time))
    }

    @Test fun typingDuringDisconnectKeepsTheBufferAndRequiresExplicitReviewAgainstTheLatestPcDraft() {
        receive("1", "Hey there")
        sync.disconnect()
        assertTrue(sync.view.canType)
        assertEquals("Hey there", sync.view.editorText)
        sync.edit("Hey there", "Hey, there")
        sync.edit("Hey, there", "Hey, there.")
        assertEquals("Hey, there.", sync.view.editorText)
        assertNull(sync.view.sendable)
        assertNull(sync.begin(time))

        val resumed = checkNotNull(sync.open("pi"))
        sync.receive(resumed, frame("2", "PC changed"))
        val reviewed = checkNotNull(sync.view.recoveryBasis)
        assertEquals("Hey, there.", sync.view.editorText)
        assertTrue(sync.view.canType)
        assertNull(sync.begin(time))
        assertNull(sync.view.sendable)

        sync.receive(resumed, frame("3", "PC changed again"))
        assertFalse(sync.applyRecovery(reviewed, "Hey, there."))
        val latest = checkNotNull(sync.view.recoveryBasis)
        assertFalse(sync.applyRecovery(latest, "Hey, there"))
        assertTrue(sync.applyRecovery(latest, "Hey, there."))
        val write = checkNotNull(sync.begin(time))
        assertEquals(latest, write.basis)
        assertEquals("Hey, there.", write.text)
        assertNull(sync.view.sendable)
    }

    @Test fun lostEchoExpiresWithoutReplayAndEmptyDeletionRemainsRecoverable() {
        receive("1", "pc")
        sync.edit("pc", "")
        val deleting = checkNotNull(sync.begin(time))
        sync.acknowledge(deleting, "new")
        sync.expire(deleting, deleting.deadline - 1)
        assertEquals("", sync.view.pending)
        sync.expire(deleting, deleting.deadline)
        assertEquals("", sync.view.recovery)
        assertNull(sync.begin(time))
        val fresh = checkNotNull(sync.open("pi"))
        sync.receive(fresh, frame("fresh", ""))
        assertNull(sync.begin(time))
        assertEquals("", sync.view.recovery)
    }

    @Test fun anExternalRevisionAfterAnAppliedEditIsNotAnEchoEvenWithIdenticalText() {
        receive("1", "pc")
        sync.edit("pc", "draft")
        val old = checkNotNull(sync.begin(time))
        sync.edit("draft", "draft+")
        receive("pc-cursor", "draft")
        sync.acknowledge(old, "applied-but-not-observed")
        assertEquals("draft", sync.view.text)
        assertEquals("draft+", sync.view.recovery)
        assertNull(sync.begin(time))
    }

    @Test fun unsupportedFreshSelectionDoesNotReuseAnotherPanesBaselineOrRecovery() {
        receive("1", "old")
        sync.edit("old", "private")
        sync.disconnect()
        val replacement = PiDraftSync()
        val replacementFeed = checkNotNull(replacement.open("next"))
        replacement.disconnect(unsupported = true)
        replacement.receive(replacementFeed, frame("late", "late", "next"))
        assertEquals(DraftLink.UNSUPPORTED, replacement.view.link)
        assertNull(replacement.view.recovery)
        assertNull(replacement.view.text)
        assertNull(replacement.view.sendable)
        assertNull(replacement.begin(time))
        assertEquals("private", sync.view.recovery)
    }
}
