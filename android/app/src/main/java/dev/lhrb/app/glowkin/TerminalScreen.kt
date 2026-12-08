package dev.lhrb.app.glowkin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.ui.theme.PlexMono

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalScreen(
    title: String,
    output: String,
    command: TextFieldState,
    onSubmit: () -> Unit,
    onKey: (TerminalKey) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val terminalText = MaterialTheme.typography.bodyMedium.copy(fontFamily = PlexMono)
    Scaffold(
        modifier = modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_back), contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Column(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                if (output.isNotEmpty()) {
                    SelectionContainer {
                        Text(output, style = terminalText, color = colors.onSurface)
                    }
                }
                BasicTextField(
                    state = command,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Terminal command" },
                    textStyle = terminalText.copy(color = colors.onSurface),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Go,
                    ),
                    onKeyboardAction = { onSubmit() },
                    cursorBrush = SolidColor(colors.primary),
                    decorator = { input ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
                            Text("$", Modifier.padding(end = 8.dp), color = colors.primary, style = terminalText)
                            Box(Modifier.weight(1f)) {
                                if (command.text.isEmpty()) {
                                    Text(
                                        "Type a command",
                                        Modifier.clearAndSetSemantics {},
                                        color = colors.onSurfaceVariant,
                                        style = terminalText,
                                    )
                                }
                                input()
                            }
                        }
                    },
                )
            }
            TerminalKeys(onKey)
        }
    }
}

internal enum class TerminalKey(val label: String, val description: String = label) {
    ESC("ESC", "Escape"), SLASH("/", "Slash"), DASH("-", "Hyphen"), HOME("HOME", "Home"),
    UP("↑", "Up arrow"), END("END", "End"), TAB("TAB", "Tab"), CTRL("CTRL", "Control"),
    ALT("ALT", "Alt"), LEFT("←", "Left arrow"), DOWN("↓", "Down arrow"), RIGHT("→", "Right arrow"),
}

@Composable
private fun TerminalKeys(onKey: (TerminalKey) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = if (maxWidth >= 288.dp) 6 else 3
            Column {
                TerminalKey.entries.chunked(columns).forEach { keys ->
                    Row {
                        keys.forEach { key ->
                            TextButton(
                                onClick = { onKey(key) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Text(
                                    key.label,
                                    Modifier.clearAndSetSemantics { contentDescription = key.description },
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
