package dev.lhrb.app.glowkin.features.openproject.adapters.inbound.android

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectBridge
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectLaunch
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectPicker
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectPickerState
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal class ProjectPickerUiState(
    val sessionId: String,
    val path: List<ProjectFolder>,
    val children: List<ProjectFolder>,
    val loading: Boolean,
    val launching: Boolean,
    val error: String?,
    val available: Boolean,
    val canOpen: Boolean,
    val canRetryLoad: Boolean,
    val opened: Boolean,
) {
    val canEnter: Boolean get() = available && !loading && !launching && !opened
    val showEmpty: Boolean get() = canOpen && children.isEmpty() && error == null
}

internal class ProjectPickerViewModel : ViewModel() {
    private class Session(val bridge: ProjectBridge, val scope: CoroutineScope) {
        // A saved dialog ID must not match a new picker after process death.
        val id = UUID.randomUUID().toString()
        val picker = ProjectPicker(bridge)
        var published: ProjectPickerState? = null
    }

    private var bridge: ProjectBridge? = null
    private var session: Session? = null
    private val mutableUiState = MutableStateFlow<ProjectPickerUiState?>(null)
    val uiState = mutableUiState.asStateFlow()

    fun setBridge(bridge: ProjectBridge?) {
        this.bridge = bridge
        session?.let(::publish)
    }

    fun start(bridge: ProjectBridge): String? {
        if (bridge !== this.bridge || session != null) return null
        val parent = viewModelScope.coroutineContext
        val active = Session(bridge, CoroutineScope(parent + Job(parent.job)))
        session = active
        active.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            active.picker.state.collect { publish(active) }
        }
        active.runAction { load() }
        return active.id
    }

    fun enter(shown: ProjectPickerUiState, folder: ProjectFolder) {
        if (shown.canEnter) liveSession(shown)?.runAction { enter(folder) }
    }

    fun up(shown: ProjectPickerUiState) {
        if (shown.canEnter) liveSession(shown)?.runAction { up() }
    }

    fun retry(shown: ProjectPickerUiState) {
        if (shown.canRetryLoad) liveSession(shown)?.runAction { load() }
    }

    fun open(shown: ProjectPickerUiState) {
        if (shown.canOpen) liveSession(shown)?.runAction { open() }
    }

    fun dismiss(shown: ProjectPickerUiState): Boolean {
        val active = currentSession(shown) ?: return false
        if (shown.launching || shown.opened) return false
        end(active)
        return true
    }

    // Acceptance stays in state until the matching UI handles it, even if the bridge disappeared.
    fun consumeOpened(sessionId: String): Boolean {
        val active = session?.takeIf { it.id == sessionId } ?: return false
        if (active.picker.state.value.launchOutcome != ProjectLaunch.ACCEPTED) return false
        end(active)
        return true
    }

    private fun currentSession(shown: ProjectPickerUiState): Session? = session?.takeIf {
        // Both lifecycle collection and mapping can lag behind a newer listing or launch.
        shown === uiState.value && it.published === it.picker.state.value
    }

    private fun liveSession(shown: ProjectPickerUiState): Session? = currentSession(shown)?.takeIf {
        it.bridge === bridge
    }

    private fun Session.runAction(action: suspend ProjectPicker.() -> Unit) {
        // Update the use case before another tap can act on the same listing.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                picker.action()
            } finally {
                publish(this@runAction)
            }
        }
    }

    private fun publish(active: Session) {
        if (session !== active) return
        val state = active.picker.state.value
        val available = active.bridge === bridge
        if (state === active.published && available == uiState.value?.available) return
        active.published = state
        mutableUiState.value = state.toUiState(active.id, available)
    }

    private fun end(active: Session) {
        session = null
        mutableUiState.value = null
        active.scope.cancel()
    }
}

private fun ProjectPickerState.toUiState(sessionId: String, available: Boolean): ProjectPickerUiState {
    val launchError = when (launchOutcome) {
        ProjectLaunch.REJECTED -> "The PC couldn't open this project. Check the PC and try again."
        ProjectLaunch.UNCERTAIN -> "Couldn't confirm whether the project opened. Check the PC before trying again."
        else -> null
    }
    val listError = failedListing?.let {
        val folder = it.lastOrNull()?.name ?: "~/workspace"
        "Couldn't load folders in $folder. Try again."
    }
    return ProjectPickerUiState(
        sessionId = sessionId,
        path = path,
        children = children,
        loading = loading,
        launching = launching,
        error = listOfNotNull(launchError, listError).joinToString(" ").ifEmpty { null },
        available = available,
        canOpen = available && canOpen,
        canRetryLoad = available && failedListing != null,
        opened = launchOutcome == ProjectLaunch.ACCEPTED,
    )
}
