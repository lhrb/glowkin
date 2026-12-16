package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiModelPickerView
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Preview(name = "Model picker · interactive", widthDp = 360, heightDp = 480)
@Composable
private fun PiModelPickerPreview() {
    var picker by remember { mutableStateOf<PiModelPickerView?>(null) }
    val scope = rememberCoroutineScope()
    var settings by remember {
        val models = listOf(
            PiModel("example", "atlas", "Atlas"),
            PiModel("example", "atlas-mini", "Atlas Mini"),
            PiModel("example", "nova", "Nova"),
        )
        mutableStateOf(PiModelSettings("0", models, models.first(), "medium", listOf("low", "medium", "high")))
    }
    GlowkinTheme(dynamicColor = false) {
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.padding(16.dp), contentAlignment = Alignment.BottomCenter) {
                PiComposer(
                    draft = "",
                    canEdit = true,
                    syncing = false,
                    onDraftChange = { _, _ -> },
                    showSend = true,
                    onSend = null,
                    modelPicker = {
                        PiModelPicker(
                            picker = picker,
                            modelLabel = settings.model?.name,
                            live = true,
                            canChoose = picker?.changing != true,
                            onOpen = { picker = PiModelPickerView(PiModelSettingsResult.Available(settings)) },
                            onChoose = { revision, choice ->
                                if (revision == settings.revision && settings.offers(choice)) {
                                    val pending = PiModelPickerView(PiModelSettingsResult.Available(settings), changing = true)
                                    picker = pending
                                    scope.launch {
                                        delay(700)
                                        if (picker === pending) {
                                            settings = when (choice) {
                                                is PiModelChoice.Effort -> settings.copy(effort = choice.effort)
                                                is PiModelChoice.Model -> settings.copy(model = settings.models.first {
                                                    it.provider == choice.provider && it.id == choice.id
                                                })
                                            }.copy(revision = (revision.toInt() + 1).toString())
                                            picker = PiModelPickerView(PiModelSettingsResult.Available(settings))
                                        }
                                    }
                                }
                            },
                            onClose = { picker = null },
                        )
                    },
                )
            }
        }
    }
}
