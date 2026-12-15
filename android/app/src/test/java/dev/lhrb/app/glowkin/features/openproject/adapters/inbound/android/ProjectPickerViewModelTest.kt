package dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android

import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectLaunch
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
class ProjectPickerViewModelTest {
    private val folder = ProjectFolder("opaque:4", "Project")
    private val bridge = FakeBridge()
    private val model = ProjectPickerViewModel()
    private val shown get() = checkNotNull(model.uiState.value)

    @Before fun setMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After fun resetMain() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun `loading and failed listings block stale actions and retry the failed folder`() = runTest {
        val listing = CompletableDeferred<List<ProjectFolder>>()
        bridge.list = { if (it.isEmpty()) listing.await() else throw IOException() }
        start()
        runCurrent()
        assertTrue(shown.loading)
        assertFalse(shown.canOpen)
        model.open(shown)
        model.enter(shown, folder)
        assertEquals(listOf(""), bridge.reads)
        assertTrue(bridge.launches.isEmpty())

        listing.complete(listOf(folder))
        runCurrent()
        val root = shown
        model.enter(root, folder)
        assertEquals(emptyList<ProjectFolder>(), shown.path)
        assertEquals(listOf(folder), shown.children)
        assertTrue(shown.canRetryLoad)
        assertEquals("Couldn't load folders in Project. Try again.", shown.error)
        model.open(root)
        assertTrue(bridge.launches.isEmpty())

        bridge.list = { emptyList() }
        model.retry(shown)
        assertEquals(listOf("", folder.id, folder.id), bridge.reads)
        assertEquals(listOf(folder), shown.path)
        assertTrue(shown.canOpen)
        assertTrue(shown.showEmpty)
        assertFalse(shown.canRetryLoad)
        assertNull(shown.error)
    }

    @Test fun `accepted launch survives detachment and can be acknowledged once without replay`() = runTest {
        val result = CompletableDeferred<ProjectLaunch>()
        bridge.launchResult = { result.await() }
        val id = start()
        val ready = shown
        model.open(ready)
        runCurrent()
        assertTrue(shown.launching)
        assertFalse(model.dismiss(shown))
        model.open(ready)
        model.setBridge(null)

        result.complete(ProjectLaunch.ACCEPTED)
        runCurrent()
        assertTrue(shown.opened)
        assertEquals(id, shown.sessionId)
        assertFalse(shown.available)
        model.setBridge(bridge)
        model.open(shown)
        assertFalse(model.consumeOpened("other session"))
        assertTrue(model.consumeOpened(id))
        assertFalse(model.consumeOpened(id))
        assertNull(model.uiState.value)
        assertEquals(listOf(""), bridge.reads)
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `uncertain launch stays visible and cannot replay after reattachment or navigation`() = runTest {
        bridge.list = { if (it.isEmpty()) listOf(folder) else emptyList() }
        bridge.launchResult = { ProjectLaunch.UNCERTAIN }
        val id = start()
        val ready = shown
        model.open(ready)
        val warning = "Couldn't confirm whether the project opened. Check the PC before trying again."
        assertEquals(warning, shown.error)
        assertFalse(shown.canOpen)
        assertFalse(shown.opened)
        assertFalse(model.consumeOpened(id))

        model.setBridge(null)
        model.setBridge(bridge)
        assertEquals(id, shown.sessionId)
        model.enter(shown, folder)
        assertEquals(listOf(folder), shown.path)
        assertEquals(warning, shown.error)
        model.open(ready)
        model.open(shown)
        assertEquals(listOf("", folder.id), bridge.reads)
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `rejection permits only a new explicit open`() = runTest {
        bridge.launchResult = { ProjectLaunch.REJECTED }
        start()
        val ready = shown
        model.open(ready)
        assertEquals("The PC couldn't open this project. Check the PC and try again.", shown.error)
        assertTrue(shown.canOpen)
        assertFalse(shown.canRetryLoad)
        model.open(ready)
        model.retry(shown)
        assertEquals(listOf(""), bridge.launches)

        bridge.launchResult = { ProjectLaunch.ACCEPTED }
        model.open(shown)
        assertTrue(shown.opened)
        assertEquals(listOf("", ""), bridge.launches)
    }

    @Test fun `replacement bridge cannot retarget an open picker or its stale callbacks`() = runTest {
        bridge.list = { listOf(folder) }
        val id = start()
        val ready = shown
        val replacement = FakeBridge()
        model.setBridge(replacement)
        assertEquals(id, shown.sessionId)
        assertFalse(shown.available)
        assertFalse(shown.canOpen)
        assertEquals(listOf(folder), shown.children)
        assertNull(model.start(replacement))
        model.open(ready)
        model.enter(ready, folder)
        assertFalse(model.dismiss(ready))
        assertTrue(model.dismiss(shown))
        assertNull(model.start(bridge))
        val nextId = model.start(replacement)
        assertNotNull(nextId)
        assertNotEquals(id, nextId)
        model.open(ready)
        assertEquals(listOf(""), bridge.reads)
        assertTrue(bridge.launches.isEmpty())
        assertEquals(listOf(""), replacement.reads)
        assertTrue(replacement.launches.isEmpty())
    }

    private fun start(): String {
        model.setBridge(bridge)
        return checkNotNull(model.start(bridge))
    }

    private class FakeBridge : ProjectBridge {
        val reads = mutableListOf<String>()
        val launches = mutableListOf<String>()
        var list: suspend (String) -> List<ProjectFolder> = { emptyList() }
        var launchResult: suspend () -> ProjectLaunch = { ProjectLaunch.ACCEPTED }

        override suspend fun listFolders(folder: String): List<ProjectFolder> {
            reads += folder
            return list(folder)
        }

        override suspend fun launch(folder: String): ProjectLaunch {
            launches += folder
            return launchResult()
        }
    }
}
