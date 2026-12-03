package dev.lhrb.app.glowkin

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

private val previewImplement = PiSlashCommand("/implement", "/implement", "Implement an approved change.")
private val previewPlan = PiSlashCommand("/skill:plan-feature", "Plan feature", "Plan the next reviewable change.")
private val previewNew = PiSlashCommand("/new", "New chat", "Start a new Pi conversation.")

@Preview(name = "Commands · closed (interactive)", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsClosedPreview() = PiCommandsPreview()

@Preview(name = "Commands · browse, narrow, large text, dark", widthDp = 320, heightDp = 420,
    fontScale = 1.4f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiCommandsBrowsePreview() = PiCommandsPreview { browse() }

@Preview(name = "Commands · filtered by skill slug", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsFilteredPreview() = PiCommandsPreview { edit("/plan-feature") }

@Preview(name = "Commands · selected skill and arguments", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsChipPreview() = PiCommandsPreview {
    select(previewPlan)
    edit("Improve the daily export")
}

@Preview(name = "Commands · new chat confirmation", widthDp = 400, heightDp = 420)
@Composable
private fun PiNewChatConfirmationPreview() = PiCommandsPreview {
    edit("/new")
    select(previewNew)
}

@Composable
private fun PiCommandsPreview(start: PiComposerCommands.() -> Unit = {}) {
    var draft by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf("") }
    val commands = remember {
        PiComposerCommands(
            catalog = listOf(previewImplement, previewPlan, previewNew),
            onPrompt = { invocation, _ -> feedback = "Preview: sent $invocation" },
            onNewChat = { feedback = "Preview: New chat confirmed" },
        ).apply(start)
    }
    GlowkinTheme(dynamicColor = false) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.imePadding().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (feedback.isNotEmpty()) Text(feedback, style = MaterialTheme.typography.bodySmall)
                    PiComposer(
                        draft = draft,
                        canEdit = true,
                        syncing = false,
                        onDraftChange = { _, text -> draft = text },
                        showSend = draft.isNotBlank(),
                        onSend = {
                            draft = ""
                            feedback = "Preview: sent message"
                        },
                        commands = commands,
                    )
                }
            }
        }
    }
}
