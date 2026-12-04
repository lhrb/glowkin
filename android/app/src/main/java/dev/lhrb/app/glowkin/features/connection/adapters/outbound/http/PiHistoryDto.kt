@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.lhrb.app.glowkin.features.connection.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

private val HistoryNodeId = Regex("[A-Za-z0-9_-]{1,64}")
private val HistoryToken = Regex("[0-9a-f]{32}")

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiHistoryDto(
    val revision: String,
    val currentId: String?,
    val nodes: List<PiHistoryNodeDto>,
    val navigation: PiHistoryNavigationDto? = null,
) {
    fun toDomain(): PiHistorySnapshot {
        if (!HistoryToken.matches(revision) || nodes.size > 512) invalidProtocol()
        val seen = HashSet<String>()
        val tree = nodes.map { (id, parentId, label) ->
            if (!HistoryNodeId.matches(id) || (parentId != null && parentId !in seen) || !seen.add(id) ||
                label.codePoints().anyMatch { Character.isISOControl(it) || Character.getType(it) == Character.FORMAT.toInt() ||
                    it == 0x2028 || it == 0x2029 } ||
                !Charsets.UTF_8.newEncoder().canEncode(label) || label.toByteArray(Charsets.UTF_8).size !in 1..256) invalidProtocol()
            PiHistoryNode(id, parentId, label)
        }
        if (currentId != null && currentId !in seen) invalidProtocol()
        return PiHistorySnapshot(revision, currentId, tree, navigation?.toDomain())
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiHistoryNodeDto(val id: String, val parentId: String?, val label: String)

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiHistoryNavigationDto(val id: String, val state: String) {
    fun toDomain(): PiHistoryNavigation {
        if (!HistoryToken.matches(id)) invalidProtocol()
        val status = when (state) {
            "pending" -> PiHistoryNavigationState.PENDING
            "succeeded" -> PiHistoryNavigationState.SUCCEEDED
            "cancelled" -> PiHistoryNavigationState.CANCELLED
            "uncertain" -> PiHistoryNavigationState.UNCERTAIN
            else -> invalidProtocol()
        }
        return PiHistoryNavigation(id, status)
    }
}
