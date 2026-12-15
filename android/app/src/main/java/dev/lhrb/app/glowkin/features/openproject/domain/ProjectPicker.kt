package dev.lhrb.app.glowkin.features.openproject.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

internal interface ProjectBridge {
    suspend fun listFolders(folder: String): List<ProjectFolder>
    suspend fun launch(folder: String): ProjectLaunch
}

internal data class ProjectFolder(val id: String, val name: String)

internal enum class ProjectLaunch { ACCEPTED, REJECTED, UNCERTAIN }

internal data class ProjectPickerState(
    val path: List<ProjectFolder> = emptyList(),
    val children: List<ProjectFolder> = emptyList(),
    val loading: Boolean = false,
    val launching: Boolean = false,
    val launchOutcome: ProjectLaunch? = null,
    val failedListing: List<ProjectFolder>? = null,
    val canOpen: Boolean = false,
)

internal class ProjectPicker(private val bridge: ProjectBridge) {
    private val action = Mutex()
    private val mutableState = MutableStateFlow(ProjectPickerState())
    val state: StateFlow<ProjectPickerState> = mutableState.asStateFlow()

    suspend fun load() = read { it.failedListing ?: it.path }

    suspend fun enter(folder: ProjectFolder) = read { current ->
        current.children.firstOrNull { it.id == folder.id }?.let { current.path + it }
    }

    suspend fun up() = read { current ->
        current.path.takeIf { it.isNotEmpty() }?.dropLast(1)
    }

    suspend fun open(): Boolean {
        // Drop taps that arrive during another action rather than queuing them.
        if (!action.tryLock()) return false
        try {
            val current = state.value
            if (!current.canOpen) return false
            currentCoroutineContext().ensureActive()
            mutableState.value = current.copy(launching = true, launchOutcome = null, failedListing = null, canOpen = false)
            val result = try {
                bridge.launch(current.path.folderId())
            } catch (e: CancellationException) {
                finishLaunch(current, ProjectLaunch.UNCERTAIN)
                throw e
            } catch (_: Exception) {
                ProjectLaunch.UNCERTAIN
            }
            finishLaunch(current, result)
            return result == ProjectLaunch.ACCEPTED
        } finally {
            action.unlock()
        }
    }

    private fun finishLaunch(current: ProjectPickerState, result: ProjectLaunch) {
        mutableState.value = current.copy(
            launchOutcome = result,
            failedListing = null,
            canOpen = result == ProjectLaunch.REJECTED,
        )
    }

    private suspend fun read(destination: (ProjectPickerState) -> List<ProjectFolder>?) {
        if (!action.tryLock()) return
        try {
            val current = state.value
            val path = destination(current) ?: return
            currentCoroutineContext().ensureActive()
            val terminalLaunch = current.launchOutcome?.takeUnless { it == ProjectLaunch.REJECTED }
            mutableState.value = current.copy(
                loading = true, launchOutcome = terminalLaunch, failedListing = null, canOpen = false,
            )
            mutableState.value = try {
                val children = bridge.listFolders(path.folderId())
                ProjectPickerState(
                    path = path, children = children, launchOutcome = terminalLaunch, canOpen = terminalLaunch == null,
                )
            } catch (e: CancellationException) {
                mutableState.value = current
                throw e
            } catch (_: Exception) {
                current.copy(launchOutcome = terminalLaunch, failedListing = path)
            }
        } finally {
            action.unlock()
        }
    }
}

private fun List<ProjectFolder>.folderId(): String = lastOrNull()?.id.orEmpty()
