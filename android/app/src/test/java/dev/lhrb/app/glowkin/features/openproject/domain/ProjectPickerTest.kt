package dev.lhrb.app.glowkin.features.openproject.domain

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProjectPickerTest {
    private val group = ProjectFolder("opaque:7", "Group")
    private val project = ProjectFolder("opaque:9", "Project")
    private val bridge = FakeBridge()
    private val picker = ProjectPicker(bridge)
    private val state get() = picker.state.value

    @Test fun `root must be loaded before it can be opened`() = runBlocking {
        assertFalse(state.canOpen)
        assertNull(state.failedListing)
        assertFalse(picker.open())
        assertTrue(bridge.launches.isEmpty())

        picker.load()
        assertTrue(state.path.isEmpty())
        assertTrue(state.children.isEmpty())
        assertTrue(state.canOpen)
        assertTrue(picker.open())
        assertEquals(listOf(""), bridge.reads)
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `accepted launch cannot replay even after another read`() = runBlocking {
        picker.load()
        assertTrue(picker.open())
        assertFalse(state.canOpen)
        assertFalse(picker.open())

        picker.load()
        assertEquals(listOf("", ""), bridge.reads)
        assertFalse(state.canOpen)
        assertFalse(picker.open())
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `up follows the listed path and launch uses the selected opaque id`() = runBlocking {
        bridge.list = { id ->
            when (id) {
                "" -> listOf(group)
                group.id -> listOf(project)
                else -> emptyList()
            }
        }
        picker.load()
        picker.enter(group)
        picker.enter(project)
        assertEquals(listOf(group, project), state.path)
        picker.up()
        assertEquals(listOf(group), state.path)
        assertEquals(listOf(project), state.children)
        assertTrue(picker.open())
        assertEquals(listOf("", group.id, project.id, group.id), bridge.reads)
        assertEquals(listOf(group.id), bridge.launches)
    }

    @Test fun `failed listing keeps the current path and retry reads the failed destination`() = runBlocking {
        bridge.list = { if (it.isEmpty()) listOf(group) else throw IOException() }
        picker.load()
        picker.enter(group)
        assertTrue(state.path.isEmpty())
        assertEquals(listOf(group), state.children)
        assertEquals(listOf(group), state.failedListing)
        assertFalse(state.loading)

        bridge.list = { listOf(project) }
        picker.load()
        assertEquals(listOf(group), state.path)
        assertEquals(listOf(project), state.children)
        assertEquals(listOf("", group.id, group.id), bridge.reads)
        assertTrue(state.canOpen)
        assertNull(state.failedListing)
        assertNull(state.launchOutcome)
    }

    @Test fun `rapid taps neither overlap nor queue reads or launches`() = runBlocking {
        val listing = CompletableDeferred<List<ProjectFolder>>()
        bridge.list = { listing.await() }
        val load = async(start = CoroutineStart.UNDISPATCHED) { picker.load() }
        assertTrue(state.loading)
        assertFalse(state.canOpen)
        picker.load()
        assertFalse(picker.open())
        listing.complete(listOf(group))
        load.await()

        val result = CompletableDeferred<ProjectLaunch>()
        bridge.start = { result.await() }
        val open = async(start = CoroutineStart.UNDISPATCHED) { picker.open() }
        assertTrue(state.launching)
        assertFalse(state.canOpen)
        picker.enter(group)
        assertFalse(picker.open())
        result.complete(ProjectLaunch.ACCEPTED)
        assertTrue(open.await())
        assertFalse(state.launching)
        assertEquals(listOf(""), bridge.reads)
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `uncertain launch never replays even after navigating and reloading`() = runBlocking {
        bridge.list = { listOf(group) }
        bridge.start = { ProjectLaunch.UNCERTAIN }
        picker.load()
        assertFalse(picker.open())
        assertFalse(state.canOpen)
        assertNull(state.failedListing)
        assertEquals(ProjectLaunch.UNCERTAIN, state.launchOutcome)

        picker.enter(group)
        picker.load()
        assertEquals(listOf(group), state.path)
        assertEquals(ProjectLaunch.UNCERTAIN, state.launchOutcome)
        assertFalse(state.canOpen)
        assertFalse(picker.open())
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `rejection reports a launch error without retrying the mutation`() = runBlocking {
        bridge.start = { ProjectLaunch.REJECTED }
        picker.load()
        assertFalse(picker.open())
        assertEquals(ProjectLaunch.REJECTED, state.launchOutcome)
        assertNull(state.failedListing)
        assertTrue(state.canOpen)
        assertEquals(listOf(""), bridge.launches)
    }

    @Test fun `read cancellation propagates without leaving a busy or failed listing`() = runBlocking {
        val cancellation = CancellationException("cancel read")
        bridge.list = { throw cancellation }
        assertSame(cancellation, runCatching { picker.load() }.exceptionOrNull())
        assertFalse(state.loading)
        assertNull(state.failedListing)
        assertNull(state.launchOutcome)
        assertFalse(state.canOpen)

        bridge.list = { emptyList() }
        picker.load()
        assertTrue(state.canOpen)
    }

    @Test fun `launch cancellation propagates and blocks replay`() = runBlocking {
        val cancellation = CancellationException("cancel launch")
        bridge.start = { throw cancellation }
        picker.load()
        assertSame(cancellation, runCatching { picker.open() }.exceptionOrNull())
        assertFalse(state.launching)
        assertFalse(state.canOpen)
        assertFalse(picker.open())
        assertEquals(listOf(""), bridge.launches)
    }

    private class FakeBridge : ProjectBridge {
        val reads = mutableListOf<String>()
        val launches = mutableListOf<String>()
        var list: suspend (String) -> List<ProjectFolder> = { emptyList() }
        var start: suspend (String) -> ProjectLaunch = { ProjectLaunch.ACCEPTED }

        override suspend fun listFolders(folder: String): List<ProjectFolder> {
            reads += folder
            return list(folder)
        }

        override suspend fun launch(folder: String): ProjectLaunch {
            launches += folder
            return start(folder)
        }
    }
}
