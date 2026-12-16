package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiModelPickerView
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
internal fun PiModelPicker(
    picker: PiModelPickerView?,
    modelLabel: String?,
    live: Boolean,
    canChoose: Boolean,
    onOpen: () -> Unit,
    onChoose: (String, PiModelChoice) -> Unit,
    onClose: () -> Unit,
) {
    val expanded = picker != null
    val settings = (picker?.read as? PiModelSettingsResult.Available)?.settings?.takeIf { live }
    var showModels by remember(expanded) { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        TextButton(
            onClick = onOpen,
            contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.heightIn(min = 48.dp).semantics {
                onClick(label = "Choose model and effort", action = null)
            },
        ) {
            Text(
                modelLabel ?: "Model & effort",
                style = MaterialTheme.typography.terminalMetadata,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onClose,
            modifier = Modifier.width(320.dp),
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            if (picker != null) {
                val failure = (picker.read as? PiModelSettingsResult.Failed)?.failure
                val status = when {
                    !live -> "Model settings require the same live, input-enabled Pi conversation."
                    failure != null -> failure.readMessage()
                    settings == null -> "Reading settings…"
                    !canChoose && !picker.changing -> "Changes are available when Pi is idle and the draft has synced."
                    else -> null
                }
                PickerProgress(changing = picker.changing, reading = live && picker.read == null)
                status?.let { PickerNotice(it) }
                picker.changeFailure?.let { PickerNotice(it.changeMessage()) }
                if (settings != null) {
                    val enabled = canChoose && !picker.changing
                    if (showModels) {
                        DropdownMenuItem(
                            text = { Text("Reasoning effort") },
                            leadingIcon = { PickerChevron(90f) },
                            onClick = { showModels = false },
                            modifier = Modifier.heightIn(min = 48.dp).semantics {
                                onClick(label = "Back to reasoning effort", action = null)
                            },
                        )
                        if (settings.models.isEmpty()) PickerNotice("No models available in Pi.")
                        for (model in settings.models) {
                            val choice = PiModelChoice.Model(model.provider, model.id)
                            val selected = settings.isCurrent(choice)
                            val label = model.name.ifBlank { model.id }
                            DropdownMenuItem(
                                text = {
                                    Column(Modifier.padding(vertical = 4.dp)) {
                                        Text(label)
                                        Text(
                                            if (label == model.id) model.provider else "${model.provider} · ${model.id}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                },
                                trailingIcon = {
                                    // Keep row widths and wrapping independent of which model is checked.
                                    Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) {
                                        if (selected) Text("✓", Modifier.clearAndSetSemantics {},
                                            color = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                enabled = enabled && !selected,
                                colors = if (picker.changing || selected) {
                                    MenuDefaults.itemColors(disabledTextColor = MaterialTheme.colorScheme.onSurface)
                                } else MenuDefaults.itemColors(),
                                modifier = Modifier.heightIn(min = 48.dp).semantics { this.selected = selected },
                                onClick = { onChoose(settings.revision, choice) },
                            )
                        }
                    } else {
                        key(settings.revision) {
                            EffortSlider(settings, enabled, picker.changing, { showModels = true }, onChoose)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerProgress(changing: Boolean, reading: Boolean) {
    var showChangeProgress by remember { mutableStateOf(false) }
    LaunchedEffect(changing) {
        showChangeProgress = false
        if (changing) {
            delay(250)
            showChangeProgress = true
        }
    }
    Box(Modifier.fillMaxWidth().height(4.dp).padding(horizontal = 16.dp)) {
        if (reading || (changing && showChangeProgress)) {
            LinearProgressIndicator(Modifier.fillMaxWidth().semantics {
                if (changing) contentDescription = "Changing settings"
            })
        }
    }
}

@Composable
private fun EffortSlider(
    settings: PiModelSettings,
    enabled: Boolean,
    changing: Boolean,
    onShowModels: () -> Unit,
    onChoose: (String, PiModelChoice) -> Unit,
) {
    val efforts = (settings.efforts + settings.effort).distinct()
    val current = efforts.indexOf(settings.effort)
    var position by remember { mutableFloatStateOf(current.toFloat()) }
    var submitted by remember { mutableIntStateOf(current) }
    val displayedPosition = if (changing) submitted.toFloat() else position
    val label = efforts[displayedPosition.roundToInt()].effortLabel()
    fun choose(index: Int): Boolean {
        val choice = PiModelChoice.Effort(efforts[index])
        if (!enabled || !settings.offers(choice)) return false
        submitted = index
        onChoose(settings.revision, choice)
        return true
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(onClick = onShowModels, modifier = Modifier.heightIn(min = 48.dp).semantics {
            onClick(label = "Choose model", action = null)
        }) {
            Text(label, Modifier.weight(1f, fill = false))
            PickerChevron(-90f)
        }
        val modelLabel = settings.model?.let { it.name.ifBlank { it.id } } ?: "No model selected"
        Text(modelLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (settings.model != null && efforts.size > 1) {
            val colors = SliderDefaults.colors()
            Slider(
                value = displayedPosition,
                onValueChange = { position = it },
                onValueChangeFinished = {
                    // Preview locally while dragging; only send the final step for the displayed revision.
                    val index = position.roundToInt()
                    position = current.toFloat()
                    choose(index)
                },
                enabled = enabled,
                colors = if (changing) colors.copy(
                    disabledThumbColor = colors.thumbColor,
                    disabledActiveTrackColor = colors.activeTrackColor,
                    disabledInactiveTrackColor = colors.inactiveTrackColor,
                    disabledActiveTickColor = colors.activeTickColor,
                    disabledInactiveTickColor = colors.inactiveTickColor,
                ) else colors,
                valueRange = 0f..efforts.lastIndex.toFloat(),
                steps = efforts.size - 2,
                modifier = Modifier.semantics {
                    contentDescription = "Reasoning effort"
                    stateDescription = label
                    // With no interior steps, Material reports continuous accessibility increments.
                    if (enabled && efforts.size == 2) {
                        val other = 1 - current
                        customActions = listOf(CustomAccessibilityAction("Set effort to ${efforts[other].effortLabel()}") {
                            choose(other)
                        })
                    }
                },
            )
        } else {
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun String.effortLabel(): String = replaceFirstChar { it.titlecase() }

@Composable
private fun PickerChevron(rotation: Float = 0f) {
    Icon(painterResource(R.drawable.ic_agent_disclosure), contentDescription = null,
        modifier = Modifier.size(16.dp).rotate(rotation))
}

@Composable
private fun PickerNotice(text: String) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium)
}

private fun PiModelSettingsFailure.readMessage(): String = when (this) {
    PiModelSettingsFailure.UNSUPPORTED -> "Model settings aren't supported here. Update the PC bridge and Pi extension, or change them in Pi."
    PiModelSettingsFailure.DISABLED -> "Model settings need an input-enabled bridge. Change them in Pi."
    PiModelSettingsFailure.EXITED -> "This Pi conversation has ended."
    else -> "Couldn't read model settings. Waiting for the current Pi settings."
}

private fun PiModelSettingsFailure.changeMessage(): String = when (this) {
    PiModelSettingsFailure.BRIDGE_BUSY -> "Bridge is busy. Choose again when ready."
    PiModelSettingsFailure.CONFLICT -> "Pi was busy or the settings changed. Review the current settings before choosing again."
    PiModelSettingsFailure.UNCERTAIN -> "Couldn't confirm the change. Check the current settings before choosing again."
    PiModelSettingsFailure.INVALID -> "Pi rejected this choice. Review the current settings before choosing again."
    else -> "Couldn't change the settings. Check the current Pi settings."
}
