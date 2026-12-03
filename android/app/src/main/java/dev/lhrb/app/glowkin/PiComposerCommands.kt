package dev.lhrb.app.glowkin

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

internal data class PiSlashCommand(val invocation: String, val label: String, val description: String)

internal class PiComposerCommands(
    private val catalog: List<PiSlashCommand>,
    private val onPrompt: (invocation: String, arguments: String) -> Unit,
    private val onNewChat: () -> Unit,
) {
    private sealed interface Input {
        val text: String

        data class Search(override val text: String) : Input
        data class Arguments(override val text: String, val prompt: PiSlashCommand?) : Input
    }

    // Command edits never enter the shared draft, even after the chip is removed.
    private var input by mutableStateOf<Input?>(null)
    private var browsing by mutableStateOf(false)
    var confirmingNewChat by mutableStateOf(false)
        private set

    val text: String? get() = input?.text
    val prompt: PiSlashCommand? get() = (input as? Input.Arguments)?.prompt
    val hasDetachedArguments: Boolean get() = input is Input.Arguments && prompt == null
    val pickerOpen: Boolean get() = !confirmingNewChat && (browsing || input is Input.Search)
    val blocksChatSend: Boolean get() = input != null || browsing || confirmingNewChat

    val matches: List<PiSlashCommand>
        get() {
            val search = (input as? Input.Search)?.text.orEmpty()
            val query = if (browsing) "" else search.removePrefix("/").takeWhile { !it.isWhitespace() }
            return catalog.filter {
                it.invocation.contains(query, ignoreCase = true) || it.label.contains(query, ignoreCase = true)
            }
        }

    fun edit(text: String): Boolean {
        val current = input
        input = when {
            current is Input.Arguments -> if (text.isEmpty() && current.prompt == null) null else current.copy(text = text)
            text.startsWith('/') -> {
                browsing = false
                Input.Search(text)
            }
            current is Input.Search -> text.takeIf { it.isNotEmpty() }?.let { Input.Arguments(it, null) }
            else -> return false
        }
        return true
    }

    fun browse() {
        browsing = true
    }

    fun closePicker() {
        browsing = false
        if (input is Input.Search) input = null
    }

    fun select(command: PiSlashCommand) {
        if (command.invocation == "/new") {
            confirmingNewChat = true
            return
        }
        val arguments = when (val current = input) {
            is Input.Search -> current.text.dropWhile { !it.isWhitespace() }.trimStart()
            is Input.Arguments -> current.text
            null -> ""
        }
        input = Input.Arguments(arguments, command)
        browsing = false
    }

    fun removePrompt() {
        input = text?.takeIf { it.isNotEmpty() }?.let { Input.Arguments(it, null) }
    }

    fun sendPrompt() {
        if (pickerOpen || confirmingNewChat) return
        val arguments = input as? Input.Arguments ?: return
        val selected = arguments.prompt ?: return
        input = null
        onPrompt(selected.invocation, arguments.text)
    }

    fun dismissNewChat() {
        confirmingNewChat = false
    }

    fun confirmNewChat() {
        if (!confirmingNewChat) return
        confirmingNewChat = false
        closePicker()
        onNewChat()
    }
}

@Composable
internal fun PiCommandPicker(
    matches: List<PiSlashCommand>,
    onSelect: (PiSlashCommand) -> Unit,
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
            if (matches.isEmpty()) {
                Text("No matching commands", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp))
            }
            matches.forEach { command ->
                ListItem(
                    headlineContent = { Text(command.label) },
                    supportingContent = { Text(command.description) },
                    modifier = Modifier.clickable { onSelect(command) },
                    colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                )
            }
        }
    }
}

@Composable
internal fun PiNewChatConfirmation(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Start a new chat?") },
        text = { Text("Pi will open a new conversation.") },
        confirmButton = { Button(onClick = onConfirm) { Text("New chat") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
