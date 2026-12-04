@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.lhrb.app.glowkin.features.connection.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

private val SettingsRevision = Regex("[0-9a-f]{32}")

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiModelSettingsDto(
    val revision: String,
    val models: List<PiModelDto>,
    val model: PiModelDto?,
    val effort: String,
    val efforts: List<String>,
) {
    fun toDomain(): PiModelSettings {
        if (!SettingsRevision.matches(revision) || (model == null && efforts.isNotEmpty())) invalidProtocol()
        return PiModelSettings(revision, models.map { it.toDomain() }, model?.toDomain(), effort, efforts)
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiModelDto(val provider: String, val id: String, val name: String) {
    fun toDomain(): PiModel {
        if (!provider.fitsUtf8(1..256) || !id.fitsUtf8(1..256) || !name.fitsUtf8(0..512)) invalidProtocol()
        return PiModel(provider, id, name)
    }
}

private fun String.fitsUtf8(range: IntRange): Boolean =
    length <= range.last && Charsets.UTF_8.newEncoder().canEncode(this) && toByteArray(Charsets.UTF_8).size in range

@Serializable
internal data class PiModelChoiceDto(val kind: String, val provider: String? = null, val id: String? = null, val effort: String? = null)

internal fun PiModelChoice.toDto(): PiModelChoiceDto = when (this) {
    is PiModelChoice.Model -> PiModelChoiceDto("model", provider = provider, id = id)
    is PiModelChoice.Effort -> PiModelChoiceDto("effort", effort = effort)
}
