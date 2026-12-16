package dev.lhrb.app.glowkin.features.resumechat.adapters.inbound.android

import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
    private val currentFolder = checkNotNull(ResumeScope.CURRENT_FOLDER.folder)
    private val running = SavedChat("a", "Calendar", "Choose a time zone", currentFolder, Instant.EPOCH, alreadyOpen = true)
    private val named = SavedChat("b", "Release checklist", "Review screenshots", "/demo/reader", Instant.ofEpochSecond(1))
    private val unnamed = SavedChat("c", null, "Find unsent drafts", currentFolder, Instant.ofEpochSecond(2))

    @Before fun setMain() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun resetMain() = Dispatchers.resetMain()

    @Test fun `both scopes sort newest first and search names previews and folders`() = runTest {
        val model = ResumeChatViewModel({ listOf(running, named, unnamed) }, { true })
        model.start(ResumeScope.ALL_PROJECTS)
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
        model.start(ResumeScope.CURRENT_FOLDER)
        runCurrent()
        assertEquals(listOf(unnamed, running), model.shown.matches)
        assertEquals("Find unsent drafts", unnamed.label)
    }

    @Test fun `retry retains search and distinguishes a failed load from an empty result`() = runTest {
        var attempts = 0
        val model = ResumeChatViewModel({ if (++attempts == 1) null else emptyList() }, { true })
        model.start(ResumeScope.ALL_PROJECTS)
        model.query("release")
        assertNull(model.shown.chats)
        assertFalse(model.shown.loadFailed)
        runCurrent()
        assertTrue(model.shown.loadFailed)
        model.retry()
        assertFalse(model.shown.loadFailed)
        runCurrent()
        assertEquals(emptyList<SavedChat>(), model.shown.chats)
        assertEquals("release", model.shown.query)
    }

    @Test fun `blocked running and repeated taps do not request resume and failure preserves search`() = runTest {
        val requests = mutableListOf<SavedChat>()
        val firstResult = CompletableDeferred<Boolean>()
        val model = ResumeChatViewModel({ listOf(running, unnamed) }, {
            requests += it
            if (requests.size == 1) firstResult.await() else true
        })
        model.start(ResumeScope.CURRENT_FOLDER)
        runCurrent()
        model.resume(running, blocked = false)
        model.resume(unnamed, blocked = true)
        runCurrent()
        assertTrue(requests.isEmpty())

        model.query("drafts")
        repeat(2) { model.resume(unnamed, blocked = false) }
        runCurrent()
        assertEquals(listOf(unnamed), requests)
        assertEquals(unnamed, model.shown.opening)
        firstResult.complete(false)
        runCurrent()
        assertEquals(unnamed, model.shown.failedOpen)
        assertNull(model.shown.opening)
        assertEquals("drafts", model.shown.query)

        model.resume(unnamed, blocked = false)
        runCurrent()
        assertEquals(unnamed, model.shown.opened)
        assertNull(model.shown.failedOpen)
    }

    @Test fun `leaving cancels an open and a new picker starts without the old query`() = runTest {
        val opened = CompletableDeferred<Boolean>()
        val model = ResumeChatViewModel({ listOf(unnamed) }, { opened.await() })
        model.start(ResumeScope.CURRENT_FOLDER)
        runCurrent()
        model.query("drafts")
        model.resume(unnamed, blocked = false)
        runCurrent()
        model.leave()
        assertNull(model.uiState.value)
        model.start(ResumeScope.ALL_PROJECTS)
        opened.complete(true)
        runCurrent()
        assertEquals("", model.shown.query)
        assertNull(model.shown.opened)
    }

    private val ResumeChatViewModel.shown get() = checkNotNull(uiState.value)
}
