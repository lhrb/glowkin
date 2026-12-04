package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiModel(val provider: String, val id: String, val name: String)

internal data class PiModelSettings(
    val revision: String,
    val models: List<PiModel>,
    val model: PiModel?,
    val effort: String,
    val efforts: List<String>,
) {
    fun isCurrent(choice: PiModelChoice): Boolean = when (choice) {
        is PiModelChoice.Model -> model?.provider == choice.provider && model.id == choice.id
        is PiModelChoice.Effort -> effort == choice.effort
    }

    fun offers(choice: PiModelChoice): Boolean = !isCurrent(choice) && when (choice) {
        is PiModelChoice.Model -> models.any { it.provider == choice.provider && it.id == choice.id }
        is PiModelChoice.Effort -> model != null && choice.effort in efforts
    }
}

internal sealed interface PiModelChoice {
    data class Model(val provider: String, val id: String) : PiModelChoice
    data class Effort(val effort: String) : PiModelChoice
}

internal enum class PiModelSettingsFailure {
    INVALID, DISABLED, UNSUPPORTED, CONFLICT, EXITED, UNAVAILABLE, UNCERTAIN, BRIDGE_BUSY,
}

internal sealed interface PiModelSettingsResult {
    data class Available(val settings: PiModelSettings) : PiModelSettingsResult
    data class Failed(val failure: PiModelSettingsFailure) : PiModelSettingsResult
}

internal val PiChatSnapshot.canChangeModelSettings: Boolean
    get() = inputEnabled && activity == PiActivity.IDLE && !queued && editableDraft != null
