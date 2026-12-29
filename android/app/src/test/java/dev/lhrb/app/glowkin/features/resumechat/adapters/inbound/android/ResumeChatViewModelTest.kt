package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.PaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.PiWorkspaceTarget
import dev.lhrb.app.glowkin.features.workspace.domain.SessionTarget
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResumeChatViewModelTest {
    private val folder = "/pc/workspace/current"
    private val running = SavedChat("a", "Calendar", "Choose a time zone", folder, Instant.EPOCH, alreadyOpen = true)
    private val named = SavedChat("b", "Release checklist", "Review screenshots", "/pc/reader", Instant.ofEpochSecond(1))
    private val unnamed = SavedChat("c", null, "Find unsent drafts", folder, Instant.ofEpochSecond(2))
    private val bridge = SavedChatBridge(Endpoint.parse("bridge.test", 8080), "bridge")
    private val allProjects = SavedChatRequest(bridge)
    private val source = PiWorkspaceTarget(bridge.endpoint, PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3"),
        bridge.revision, "old")
    private val currentFolder = SavedChatRequest(bridge, source)
    private val target = source.copy(instanceId = "new")
    private val port = FakePort()
    private val model = ResumeChatViewModel(port)

    @Before fun setMain() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun `searches names previews and paths and uses the bridge folder`() = runTest {
        model.start(allProjects)
        runCurrent()
        assertEquals(listOf(unnamed, named, running), model.shown.matches)
        for (query in listOf(" release ", "SCREENSHOTS", "reader")) {
            model.query(query)
            assertEquals(listOf(named), model.shown.matches)
        }
        model.query("not found")
        assertTrue(model.shown.matches.isEmpty())
        assertEquals(3, model.shown.chats?.size)
        model.leave()
        model.start(currentFolder)
        runCurrent()
        assertEquals(listOf(allProjects, currentFolder), port.lists)
        assertEquals(folder, model.shown.folder)
        assertEquals(listOf(unnamed, running), model.shown.matches)
        assertEquals("Find unsent drafts", unnamed.label)
    }

    @Test fun `retry retains search and distinguishes a failed load from an empty result`() = runTest {
        port.listResult = SavedChatList.Failed(SavedChatFailure.UNAVAILABLE)
        model.start(allProjects)
        model.query("release")
        assertNull(model.shown.chats)
        assertNull(model.shown.loadFailure)
        runCurrent()
        assertEquals(SavedChatFailure.UNAVAILABLE, model.shown.loadFailure)
        port.listResult = SavedChatList.Available(emptyList(), null)
        model.retry()
        runCurrent()
        assertNull(model.shown.loadFailure)
        assertEquals(emptyList<SavedChat>(), model.shown.chats)
        assertEquals("release", model.shown.query)
    }

    @Test fun `already open rows submit once and reject without opening or clearing search`() = runTest {
        val firstResult = CompletableDeferred<SavedChatOutcome>()
        port.resumeResult = { firstResult.await() }
        model.start(currentFolder)
        runCurrent()
        model.query("calendar")
        model.resume(running, blocked = true)
        runCurrent()
        assertTrue(port.resumes.isEmpty())
        repeat(2) { model.resume(running, blocked = false) }
        runCurrent()
        assertEquals(running, model.shown.opening)
        assertFalse(model.leave())
        val (request, key, operationId) = port.resumes.single()
        assertEquals(currentFolder, request)
        assertEquals(running.key, key)
        assertTrue(operationId.matches(Regex("[0-9a-f]{32}")))
        firstResult.complete(SavedChatOutcome.Rejected(SavedChatFailure.CONFLICT))
        runCurrent()
        assertEquals(SavedChatFailure.CONFLICT, model.shown.openFailure)
        assertNull(model.shown.opened)
        assertEquals("calendar", model.shown.query)
        assertEquals(1, port.resumes.size)
        assertTrue(port.checks.isEmpty())
    }

    @Test fun `pending keeps opening and polls the same operation until verified`() = runTest {
        model.start(currentFolder)
        runCurrent()
        port.resumeResult = { SavedChatOutcome.Pending }
        port.checkResult = SavedChatOutcome.Pending
        model.resume(unnamed, blocked = false)
        runCurrent()
        assertEquals(unnamed, model.shown.opening)
        assertNull(model.shown.recovery)
        assertNull(model.shown.opened)
        assertEquals(1, port.resumes.size)
        assertTrue(port.checks.isEmpty())
        val operationId = port.resumes.single().third

        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(unnamed, model.shown.opening)
        assertNull(model.shown.recovery)
        assertEquals(listOf(bridge to operationId), port.checks)
        assertEquals(1, port.resumes.size)

        port.checkResult = SavedChatOutcome.Verified(target)
        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(1, port.resumes.size)
        assertEquals(List(2) { bridge to operationId }, port.checks)
        assertNull(model.shown.opening)
        assertNull(model.shown.recovery)
        assertEquals(target, model.shown.opened)
        model.opened { request, verified ->
            assertEquals(currentFolder, request)
            assertEquals(target, verified)
            true
        }
        assertNull(model.uiState.value)
    }

    @Test fun `repeated taps send one resume and do not relaunch while pending`() = runTest {
        model.start(allProjects)
        runCurrent()
        val firstResult = CompletableDeferred<SavedChatOutcome>()
        port.resumeResult = { firstResult.await() }
        port.checkResult = SavedChatOutcome.Pending
        repeat(3) { model.resume(running, blocked = false) }
        runCurrent()
        assertEquals(1, port.resumes.size)
        assertEquals(running, model.shown.opening)

        firstResult.complete(SavedChatOutcome.Pending)
        runCurrent()
        repeat(3) {
            model.resume(running, blocked = false)
            model.resume(unnamed, blocked = false)
            model.checkAgain()
        }
        runCurrent()
        assertEquals(1, port.resumes.size)
        assertEquals(running, model.shown.opening)
        assertNull(model.shown.recovery)
        assertTrue(port.checks.isEmpty())
    }

    @Test fun `pending wait times out into manual read only recovery without relaunching`() = runTest {
        model.start(allProjects)
        runCurrent()
        port.resumeResult = { SavedChatOutcome.Pending }
        port.checkResult = SavedChatOutcome.Pending
        model.resume(unnamed, blocked = false)
        runCurrent()
        val operationId = port.resumes.single().third

        advanceTimeBy(SAVED_CHAT_POLL_WAIT_MS + SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        assertNull(model.shown.opening)
        assertEquals(ResumeRecovery.UNCERTAIN, model.shown.recovery)
        assertNull(model.shown.opened)
        assertTrue(port.checks.size >= 5)
        assertTrue(port.checks.all { it == bridge to operationId })
        assertEquals(1, port.resumes.size)

        val checksAtTimeout = port.checks.size
        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS * 3)
        runCurrent()
        assertEquals(checksAtTimeout, port.checks.size)
        model.resume(unnamed, blocked = false)
        runCurrent()
        assertEquals(1, port.resumes.size)

        port.checkResult = SavedChatOutcome.Verified(target)
        model.checkAgain()
        runCurrent()
        assertEquals(1, port.resumes.size)
        assertEquals(target, model.shown.opened)
        assertNull(model.shown.recovery)
        assertTrue(port.checks.drop(checksAtTimeout).all { it == bridge to operationId })
        model.opened { _, verified -> verified == target }
        assertNull(model.uiState.value)
    }

    @Test fun `checks original operation without the live source and only attaches a verified target`() = runTest {
        model.start(currentFolder)
        runCurrent()
        port.resumeResult = { SavedChatOutcome.Pending }
        port.checkResult = SavedChatOutcome.Pending
        model.resume(unnamed, blocked = false)
        runCurrent()
        assertNull(model.shown.recovery)
        assertNull(model.shown.opened)
        val operationId = port.resumes.single().third

        // The accepted switch has rotated the source; an updated request must not replace the picker.
        model.start(currentFolder.copy(source = target))
        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf(bridge to operationId), port.checks)

        port.checkResult = SavedChatOutcome.Uncertain
        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        assertEquals(ResumeRecovery.UNCERTAIN, model.shown.recovery)
        assertNull(model.shown.opened)
        model.resume(unnamed, blocked = false)
        assertTrue(model.leave())
        model.start(currentFolder)
        runCurrent()
        assertEquals(ResumeRecovery.UNCERTAIN, model.shown.recovery)
        model.resume(running, blocked = false)
        assertEquals(1, port.resumes.size)

        port.checkResult = SavedChatOutcome.Verified(target)
        model.checkAgain()
        runCurrent()
        assertEquals(target, model.shown.opened)
        model.opened { request, verified ->
            assertEquals(currentFolder, request)
            assertEquals(target, verified)
            false // Workspace is not ready to attach yet.
        }
        assertEquals(ResumeRecovery.TARGET_UNAVAILABLE, model.shown.recovery)
        model.checkAgain()
        runCurrent()
        model.opened { _, verified -> verified == target }
        assertNull(model.uiState.value)
        assertEquals(List(4) { bridge to operationId }, port.checks)
    }

    @Test fun `a recorded reject allows another manual selection but a missing outcome does not`() = runTest {
        model.start(allProjects)
        runCurrent()
        port.resumeResult = { SavedChatOutcome.Pending }
        port.checkResult = SavedChatOutcome.Rejected(SavedChatFailure.UNSUPPORTED)
        model.resume(running, blocked = false)
        runCurrent()
        advanceTimeBy(SAVED_CHAT_POLL_INTERVAL_MS)
        runCurrent()
        model.resume(running, blocked = false)
        assertEquals(ResumeRecovery.UNCERTAIN, model.shown.recovery)
        assertEquals(1, port.resumes.size)
        port.checkResult = SavedChatOutcome.Rejected(SavedChatFailure.CONFLICT)
        model.checkAgain()
        runCurrent()
        assertNull(model.shown.recovery)
        assertEquals(SavedChatFailure.CONFLICT, model.shown.openFailure)
        assertEquals(1, port.resumes.size)
        port.resumeResult = { SavedChatOutcome.Verified(target) }
        model.resume(running, blocked = false)
        runCurrent()
        assertEquals(2, port.resumes.size)
        assertNotEquals(port.resumes.first().third, port.resumes.last().third)
        assertEquals(target, model.shown.opened)
    }

    private inner class FakePort : SavedChatPort {
        val lists = mutableListOf<SavedChatRequest>()
        val resumes = mutableListOf<Triple<SavedChatRequest, String, String>>()
        val checks = mutableListOf<Pair<SavedChatBridge, String>>()
        var listResult: SavedChatList? = null
        var resumeResult: suspend () -> SavedChatOutcome = { SavedChatOutcome.Verified(target) }
        var checkResult: SavedChatOutcome = SavedChatOutcome.Uncertain

        override suspend fun listSavedChats(request: SavedChatRequest): SavedChatList {
            lists += request
            return listResult ?: if (request.scope == ResumeScope.ALL_PROJECTS) SavedChatList.Available(listOf(running, named, unnamed), null)
                else SavedChatList.Available(listOf(running, unnamed), folder)
        }

        override suspend fun resumeSavedChat(request: SavedChatRequest, key: String, operationId: String): SavedChatOutcome {
            resumes += Triple(request, key, operationId)
            return resumeResult()
        }

        override suspend fun checkSavedChat(bridge: SavedChatBridge, operationId: String): SavedChatOutcome {
            checks += bridge to operationId
            return checkResult
        }
    }

    private val ResumeChatViewModel.shown get() = checkNotNull(uiState.value)
}
