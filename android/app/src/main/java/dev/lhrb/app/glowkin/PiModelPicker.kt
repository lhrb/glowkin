package dev.lhrb.app.glowkin

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.PiModelPickerView
import dev.lhrb.app.glowkin.features.connection.domain.*

// Keep the current settings first, then the short effort list and the scrollable model catalog.
@Composable
internal fun PiModelPicker(
    picker: PiModelPickerView,
    live: Boolean,
    canChoose: Boolean,
    onChoose: (String, PiModelChoice) -> Unit,
    onClose: () -> Unit,
) {
    val settings = (picker.read as? PiModelSettingsResult.Available)?.settings?.takeIf { live }
    val failure = (picker.read as? PiModelSettingsResult.Failed)?.failure
    val status = when {
        !live -> "Model settings require the same live, input-enabled Pi conversation."
        picker.changing -> "Changing settings…"
        failure != null -> failure.readMessage()
        settings == null -> "Reading settings…"
        !canChoose -> "Changes are available when Pi is idle and the draft has synced."
        else -> null
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Model & effort") },
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                if (picker.changing || (live && picker.read == null)) {
                    item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp)) }
                }
                if (status != null) {
                    item { PickerNotice(status) }
                }
                picker.changeFailure?.let { error -> item { PickerNotice(error.changeMessage()) } }
                if (settings != null) {
                    item {
                        val model = settings.model
                        Text(if (model == null) "No model selected" else "Current: ${model.label} (${model.provider})")
                        Text("Effort: ${settings.effort}")
                    }
                    val enabled = canChoose && !picker.changing
                    if (settings.efforts.isNotEmpty()) {
                        item { PickerSection("Effort") }
                        items(settings.efforts) { effort ->
                            val choice = PiModelChoice.Effort(effort)
                            ModelSettingRow(effort, null, settings.isCurrent(choice), enabled) {
                                onChoose(settings.revision, choice)
                            }
                        }
                    }
                    item { PickerSection("Models") }
                    if (settings.models.isEmpty()) item { Text("No models available in Pi.") }
                    items(settings.models) { model ->
                        val choice = PiModelChoice.Model(model.provider, model.id)
                        ModelSettingRow(model.label, "${model.provider} · ${model.id}", settings.isCurrent(choice), enabled) {
                            onChoose(settings.revision, choice)
                        }
                    }
                }
            }
        },
    )
}

private val PiModel.label: String get() = name.ifBlank { id }

@Composable
private fun PickerSection(text: String) {
    Text(text, Modifier.padding(top = 16.dp, bottom = 4.dp), style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun PickerNotice(text: String) {
    Text(text, Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun ModelSettingRow(label: String, detail: String?, selected: Boolean, enabled: Boolean, onChoose: () -> Unit) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = detail?.let { { Text(it) } },
        trailingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        modifier = Modifier.selectable(selected, enabled = enabled && !selected, role = Role.RadioButton, onClick = onChoose),
    )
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
