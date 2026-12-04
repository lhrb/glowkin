package dev.lhrb.app.glowkin.features.connection.domain

import org.junit.Assert.*
import org.junit.Test

class PiSendTest {
    private val exact = "  Reply\nπ  "
    private val old = ChatMessage("old", ChatRole.USER, exact, null)
    private val anchor = ChatMessage("anchor", ChatRole.ASSISTANT, "some reply", null)
    private val baseline = PiChatSnapshot("one", "r1", exact, listOf(old, anchor), null,
        PiActivity.IDLE, queued = false, inputEnabled = true, sendEpoch = "session")
    private val shown = baseline.sendableDraft!!
    private val attempt = baseline.prepareSend(shown)!!

    @Test fun `preflight must still allow the exact shown draft on the same branch`() {
        for (changed in listOf(baseline.copy(instanceId = "two"), baseline.copy(draftRevision = "r2"),
            baseline.copy(draft = exact.trim()), baseline.copy(draft = " \n\t"), baseline.copy(draft = null),
            baseline.copy(sendEpoch = null), baseline.copy(sendEpoch = "new branch"),
            baseline.copy(inputEnabled = false), baseline.copy(queued = true),
            baseline.copy(activity = PiActivity.WORKING), baseline.copy(activity = PiActivity.COMPACTING),
            baseline.copy(activity = PiActivity.RESPOND_ON_PC))) {
            assertNull(changed.prepareSend(shown))
        }
        assertNotNull(baseline.copy(messages = listOf(anchor)).prepareSend(shown))
    }

    @Test fun `only a complete exact new user message after the fresh anchor counts`() {
        assertFalse(attempt.isSeenIn(baseline))
        for (candidate in listOf(old.copy(id = "next", text = exact.trim()),
            old.copy(id = "next", role = ChatRole.ASSISTANT), old.copy(id = "next", textComplete = false))) {
            assertFalse(attempt.isSeenIn(baseline.copy(messages = baseline.messages + candidate)))
        }
        val newPrompt = old.copy(id = "next")
        assertTrue(attempt.isSeenIn(baseline.copy(messages = listOf(anchor, newPrompt))))
        assertFalse(attempt.isSeenIn(baseline.copy(messages = listOf(newPrompt, anchor))))
    }

    @Test fun `losing the anchor or changing branch or instance never confirms`() {
        val newPrompt = old.copy(id = "next")
        assertFalse(attempt.isSeenIn(baseline.copy(messages = listOf(newPrompt))))
        val matching = baseline.copy(messages = listOf(anchor, newPrompt))
        assertFalse(attempt.isSeenIn(matching.copy(instanceId = "two")))
        assertFalse(attempt.isSeenIn(matching.copy(sendEpoch = null)))
        assertFalse(attempt.isSeenIn(matching.copy(sendEpoch = "other")))
    }

    @Test fun `outcome-only rows do not replace the send anchor`() {
        val outcome = ChatMessage("limit", ChatRole.ASSISTANT, "", null, outcome = PiAssistantOutcome.LIMIT)
        val withOutcome = baseline.copy(messages = baseline.messages + outcome).prepareSend(shown)!!
        val next = old.copy(id = "next")
        assertFalse(withOutcome.isSeenIn(baseline))
        assertFalse(withOutcome.isSeenIn(baseline.copy(messages = listOf(outcome, next))))
        assertTrue(withOutcome.isSeenIn(baseline.copy(messages = listOf(anchor, next))))
    }

    @Test fun `empty supported baseline accepts a first message only within the same history`() {
        val fromEmpty = baseline.copy(messages = emptyList()).prepareSend(shown)!!
        assertTrue(fromEmpty.isSeenIn(baseline.copy(messages = listOf(old))))
        assertFalse(fromEmpty.isSeenIn(baseline.copy(sendEpoch = "other")))
    }
}
