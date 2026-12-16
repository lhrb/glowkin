package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme

private val previewImplement = PiCommand("implement", PiCommandKind.PROMPT, "Implement an approved change.")
private val previewPlan = PiCommand("skill:plan-feature", PiCommandKind.SKILL, "Plan the next reviewable change.")

@Preview(name = "Commands · closed (interactive)", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsClosedPreview() = PiCommandsPreview()

@Preview(name = "Commands · browse, narrow, large text, dark", widthDp = 320, heightDp = 420,
    fontScale = 1.4f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiCommandsBrowsePreview() = PiCommandsPreview { browse() }

@Preview(name = "Commands · filtered by skill slug", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsFilteredPreview() = PiCommandsPreview {
    edit("", "/")
    edit("/", "/plan-feature")
}

@Preview(name = "Commands · selected skill and arguments", widthDp = 400, heightDp = 420)
@Composable
private fun PiCommandsChipPreview() = PiCommandsPreview {
    browse()
    select(previewPlan)
    edit("", "Improve the daily export")
}

@Composable
private fun PiCommandsPreview(start: PiComposerCommands.() -> Unit = {}) {
    var draft by remember { mutableStateOf("") }
    val commands = remember {
        PiComposerCommands(
            list = { preview, request ->
                preview.listed(request, PiCommandList.Available(PiCommandCatalog("preview", listOf(previewImplement, previewPlan))))
            },
            run = { preview ->
                preview.begin()?.let { preview.finished(it, PiCommandRun.HandedToPi) } != null
            },
        ).apply(start)
    }
    val commandState by commands.state.collectAsState()
    val commandActions = remember(commands) {
        PiCommandCallbacks(
            edit = commands::edit,
            browse = commands::browse,
            refresh = commands::refresh,
            closePicker = commands::closePicker,
            select = commands::select,
            removeCommand = commands::removeCommand,
            send = commands::send,
            reviewedChat = commands::reviewedChat,
            blocksChatSendNow = { commands.view.blocksChatSend },
        )
    }
    GlowkinTheme(dynamicColor = false) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.imePadding().padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                PiComposer(
                    draft = draft,
                    canEdit = true,
                    syncing = false,
                    onDraftChange = { _, text -> draft = text },
                    showSend = draft.isNotBlank(),
                    onSend = { draft = "" },
                    commandState = commandState,
                    commandActions = commandActions,
                )
            }
        }
    }
}
