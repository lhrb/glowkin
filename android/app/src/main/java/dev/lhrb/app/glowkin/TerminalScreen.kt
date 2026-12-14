package dev.lhrb.app.glowkin

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalPane
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.TerminalStatus
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminalCommandError
import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.TerminalInputKey
import dev.lhrb.app.glowkin.ui.theme.PlexMono

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalScreen(
    workingDirectory: String?,
    pane: TerminalPane,
    showInput: Boolean,
    canInput: Boolean,
    onEdit: (String) -> Unit,
    onSubmit: () -> Unit,
    onKey: (TerminalInputKey) -> Unit,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    notice: @Composable () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val terminalText = MaterialTheme.typography.bodyMedium.copy(fontFamily = PlexMono)
    val inputEnabled = canInput && pane.status == TerminalStatus.LIVE
    val scroll = rememberScrollState()
    LaunchedEffect(scroll) {
        var previousMax = 0
        snapshotFlow { scroll.value to scroll.maxValue }.collect { (offset, max) ->
            // Follow growth only from the old tail. Keep the viewport still during scrollback.
            if (max != Int.MAX_VALUE) {
                if (max > previousMax && offset == previousMax && !scroll.isScrollInProgress) scroll.scrollTo(max)
                previousMax = max
            }
        }
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    if (workingDirectory == null) {
                        Text("Terminal")
                    } else {
                        key(workingDirectory) {
                            Text(
                                workingDirectory,
                                Modifier.horizontalScroll(rememberScrollState()),
                                fontFamily = PlexMono,
                                softWrap = false,
                                maxLines = 1,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_back), contentDescription = "Back")
                    }
                },
                actions = actions,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            notice()
            val status = when (pane.status) {
                TerminalStatus.LOADING -> "Reading terminal…"
                TerminalStatus.LIVE -> if (showInput) null else "Read-only terminal."
                TerminalStatus.REFRESHING -> "Refreshing terminal…"
                TerminalStatus.UNAVAILABLE -> "Terminal temporarily unavailable."
                TerminalStatus.TARGET_UNAVAILABLE -> "This terminal is no longer available."
                TerminalStatus.WAITING_FOR_PI ->
                    "Pi detected, but the bridge hasn’t verified structured chat. If Pi exited, go back and reopen the terminal."
            }
            status?.let {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.onSurfaceVariant)
            }
            val sendFeedback = when (pane.sendOutcome) {
                ChangeOutcome.UNCERTAIN -> "Delivery uncertain. Check the terminal before sending again."
                ChangeOutcome.REJECTED, ChangeOutcome.LAST_PANE -> "Input rejected by the bridge."
                ChangeOutcome.TARGET_UNAVAILABLE -> "Input not sent. This terminal is unavailable or no longer accepts input."
                ChangeOutcome.NOT_CONNECTED -> "Input not sent. Bridge disconnected."
                ChangeOutcome.RECONCILIATION_REQUIRED -> "Input not sent. The bridge is busy."
                ChangeOutcome.APPLIED, null -> null
            }
            sendFeedback?.let {
                Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = colors.error)
            }
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                pane.output?.let { output ->
                    val visibleOutput = remember(output) {
                        // tmux pads the capture to the pane height. Follow text, not empty rows.
                        val lastContent = output.indexOfLast { !it.isWhitespace() }
                        if (lastContent == -1) "" else {
                            val lineEnd = output.indexOf('\n', lastContent + 1)
                            if (lineEnd == -1) output else output.substring(0, lineEnd)
                        }
                    }
                    SelectionContainer { Text(visibleOutput, style = terminalText) }
                }
            }
            if (showInput) {
                val error = remember(pane.draft) { terminalCommandError(pane.draft) }
                val canRun = inputEnabled && pane.draft.isNotEmpty() && error == null
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    OutlinedTextField(
                        value = pane.draft,
                        onValueChange = onEdit,
                        modifier = Modifier.weight(1f),
                        enabled = inputEnabled,
                        label = { Text("Command") },
                        textStyle = terminalText,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Send,
                        ),
                        keyboardActions = KeyboardActions(onSend = { if (canRun) onSubmit() }),
                        isError = error != null,
                        supportingText = { Text(error ?: "Draft until you tap Run or Send.") },
                    )
                    Button(
                        onClick = onSubmit,
                        enabled = canRun,
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text("Run") }
                }
                TerminalKeys(inputEnabled, pane.draft.isEmpty(), onKey)
            }
        }
    }
}

@Composable
private fun TerminalKeys(enabled: Boolean, emptyDraft: Boolean, onKey: (TerminalInputKey) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (maxWidth >= 280.dp) 4 else 3
            Column {
                TerminalInputKey.entries.chunked(columns).forEach { keys ->
                    Row {
                        keys.forEach { key ->
                            val (label, description) = when (key) {
                                TerminalInputKey.ENTER -> "Enter" to "Enter"
                                TerminalInputKey.ESCAPE -> "Esc" to "Escape"
                                TerminalInputKey.CTRL_C -> "Ctrl+C" to "Control C"
                                TerminalInputKey.UP -> "↑" to "Up arrow"
                                TerminalInputKey.DOWN -> "↓" to "Down arrow"
                                TerminalInputKey.LEFT -> "←" to "Left arrow"
                                TerminalInputKey.RIGHT -> "→" to "Right arrow"
                            }
                            TextButton(
                                onClick = { onKey(key) },
                                enabled = enabled && (key != TerminalInputKey.ENTER || emptyDraft),
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Text(
                                    label,
                                    Modifier.clearAndSetSemantics { contentDescription = description },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        if (keys.size < columns) Spacer(Modifier.weight((columns - keys.size).toFloat()))
                    }
                }
            }
        }
    }
}
