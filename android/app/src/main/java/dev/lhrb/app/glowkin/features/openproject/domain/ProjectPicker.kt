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
    val error: String? = null,
    val canOpen: Boolean = false,
    val canRetryLoad: Boolean = false,
)

internal class ProjectPicker(private val bridge: ProjectBridge) {
    private val action = Mutex()
    private val mutableState = MutableStateFlow(ProjectPickerState())
    val state: StateFlow<ProjectPickerState> = mutableState.asStateFlow()

    private var retryPath: List<ProjectFolder>? = null
    private var terminalLaunch: ProjectLaunch? = null
    private val launchWarning: String?
        get() = if (terminalLaunch == ProjectLaunch.UNCERTAIN) {
            "Couldn't confirm whether the project opened. Check the PC before trying again."
        } else null

    suspend fun load() = read { retryPath ?: it.path }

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
            retryPath = null
            mutableState.value = current.copy(launching = true, error = null, canOpen = false, canRetryLoad = false)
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
        if (result != ProjectLaunch.REJECTED) terminalLaunch = result
        val error = if (result == ProjectLaunch.REJECTED) {
            "The PC couldn't open this project. Check the PC and try again."
        } else launchWarning
        mutableState.value = current.copy(
            error = error,
            canOpen = terminalLaunch == null,
            canRetryLoad = false,
        )
    }

    private suspend fun read(destination: (ProjectPickerState) -> List<ProjectFolder>?) {
        if (!action.tryLock()) return
        try {
            val current = state.value
            val path = destination(current) ?: return
            currentCoroutineContext().ensureActive()
            mutableState.value = current.copy(
                loading = true, error = launchWarning, canOpen = false, canRetryLoad = false,
            )
            mutableState.value = try {
                val children = bridge.listFolders(path.folderId())
                retryPath = null
                ProjectPickerState(
                    path = path, children = children, error = launchWarning, canOpen = terminalLaunch == null,
                )
            } catch (e: CancellationException) {
                mutableState.value = current
                throw e
            } catch (_: Exception) {
                retryPath = path
                val folder = path.lastOrNull()?.name ?: "~/workspace"
                val error = "Couldn't load folders in $folder. Try again."
                current.copy(error = launchWarning?.let { "$it $error" } ?: error, canRetryLoad = true)
            }
        } finally {
            action.unlock()
        }
    }
}

private fun List<ProjectFolder>.folderId(): String = lastOrNull()?.id.orEmpty()
