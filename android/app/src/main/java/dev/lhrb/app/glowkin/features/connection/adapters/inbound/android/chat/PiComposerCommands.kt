package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.lhrb.app.glowkin.features.connection.domain.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PiCommandCallbacks(
    val edit: (String, String, Boolean) -> Boolean,
    val browse: () -> Unit,
    val refresh: () -> Unit,
    val closePicker: () -> Unit,
    val select: (PiCommand) -> Boolean,
    val removeCommand: () -> Unit,
    val send: () -> Boolean,
    val reviewedChat: () -> Unit,
    val blocksChatSendNow: () -> Boolean,
)

// Compose observes a snapshot; the phone-only input and delivery policy stay JVM-testable.
internal class PiComposerCommands(
    private val list: (PiComposerCommands, PiCommandComposer.Discovery) -> Unit,
    private val run: (PiComposerCommands) -> Boolean,
    private val onReviewed: () -> Unit = {},
    private val canInteract: (PiComposerCommands) -> Boolean = { true },
) {
    private val composer = PiCommandComposer()
    private val mutableState = MutableStateFlow(composer.view)
    val state: StateFlow<PiCommandComposer.View> = mutableState.asStateFlow()
    val view: PiCommandComposer.View get() = state.value

    fun edit(before: String, text: String, wasLocal: Boolean = view.blocksChatSend): Boolean {
        if (!canInteract(this)) return true // Do not fall through to a shared draft edit.
        val wasOpen = view.pickerOpen
        val handled = update { edit(before, text, wasLocal) }
        if (!wasOpen && view.pickerOpen) refresh()
        return handled
    }

    fun browse() {
        if (!canInteract(this)) return
        update { browse() }
        refresh()
    }

    fun refresh() {
        if (canInteract(this)) update { discover() }?.let { list(this, it) }
    }
    fun closePicker() = update { closePicker() }
    fun select(command: PiCommand) = update { select(command) }
    fun removeCommand() = update { removeCommand() }
    fun send() = run(this)
    fun begin() = update { begin() }
    fun listed(request: PiCommandComposer.Discovery, result: PiCommandList) = update { listed(request, result) }
    fun finished(attempt: PiCommandComposer.Attempt, result: PiCommandRun) = update { finished(attempt, result) }
    fun restoreUncertainty() = update { restoreUncertainty() }
    fun reviewedChat() {
        if (view.outcome != PiCommandRun.Uncertain) return
        onReviewed()
        update { reviewedChat() }
        if (view.pickerOpen) refresh()
    }
    fun invalidateRoute() = update { invalidateRoute() }

    private inline fun <T> update(action: PiCommandComposer.() -> T): T =
        composer.action().also { mutableState.value = composer.view }
}

internal val PiCommandFailure.message: String get() = when (this) {
    PiCommandFailure.DISABLED -> "Pi commands are disabled on the bridge."
    PiCommandFailure.UNSUPPORTED -> "Pi commands are unsupported. Update the PC bridge and Pi extension."
    PiCommandFailure.STALE -> "Pi changed, is busy, or the command is no longer available."
    PiCommandFailure.EXITED -> "This Pi instance has exited."
    PiCommandFailure.UNAVAILABLE -> "Could not reach this Pi chat."
    PiCommandFailure.INVALID -> "The bridge rejected the command request."
    PiCommandFailure.BUSY -> "Bridge is busy."
}

@Composable
internal fun PiCommandFeedback(state: PiCommandComposer.View, onReviewed: () -> Unit) {
    val message = when {
        state.running -> "Sending command…"
        else -> when (val outcome = state.outcome) {
            PiCommandRun.HandedToPi -> "Command handed to Pi. Check the chat for its response."
            PiCommandRun.Uncertain -> "Command delivery is uncertain. Check the chat before trying again."
            is PiCommandRun.Rejected -> "Command not sent. ${outcome.failure.message}" +
                if (outcome.failure == PiCommandFailure.EXITED) "" else " Open Commands to select again."
            null -> null
        }
    }
    if (message != null) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium)
    if (state.outcome == PiCommandRun.Uncertain) {
        TextButton(onClick = onReviewed) { Text("I checked the chat") }
    }
}

@Composable
internal fun PiCommandPicker(
    state: PiCommandComposer.View,
    onSelect: (PiCommand) -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(bottom = 4.dp),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Commands", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onClose) { Text("Close") }
            }
            val message = when {
                state.outcome == PiCommandRun.Uncertain -> "Check the chat before choosing another command."
                state.loading -> "Loading commands…"
                state.listFailure != null -> state.listFailure.message
                state.emptyCatalog -> "No prompts or skills available on Pi."
                state.matches.isEmpty() -> "No matching commands"
                else -> null
            }
            if (message != null) {
                Text(message, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (state.listFailure != null && state.outcome != PiCommandRun.Uncertain) {
                TextButton(onClick = onRefresh, modifier = Modifier.padding(start = 8.dp)) { Text("Refresh commands") }
            }
            state.matches.forEach { command ->
                ListItem(
                    headlineContent = { Text(command.invocation) },
                    supportingContent = if (command.description.isEmpty()) null else ({ Text(command.description) }),
                    modifier = Modifier.clickable { onSelect(command) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                )
            }
        }
    }
}
