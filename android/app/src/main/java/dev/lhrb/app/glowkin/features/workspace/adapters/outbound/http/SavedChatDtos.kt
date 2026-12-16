@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.PaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.PiInstanceId
import dev.lhrb.app.glowkin.features.workspace.domain.PiWorkspaceTarget
import dev.lhrb.app.glowkin.features.workspace.domain.SessionTarget
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

@Serializable
internal data class SavedChatRequestDto(
    val scope: String,
    val bridgeRevision: String,
    val source: SavedChatTargetDto? = null,
    val key: String? = null,
    val operationId: String? = null,
)

internal fun SavedChatRequest.toDto(key: String? = null, operationId: String? = null) = SavedChatRequestDto(
    scope = if (source == null) "allProjects" else "thisFolder",
    bridgeRevision = bridge.revision,
    source = source?.let {
        SavedChatTargetDto(it.pane.session.id, it.pane.session.generation, it.pane.windowId, it.pane.paneId,
            it.instanceId, it.bridgeRevision)
    },
    key = key,
    operationId = operationId,
)

@Serializable
internal data class SavedChatOutcomeRequest(val operationId: String, val bridgeRevision: String)

@Serializable
@JsonIgnoreUnknownKeys
internal data class SavedChatTargetDto(
    val sessionId: String,
    val generation: String,
    val windowId: String,
    val paneId: String,
    val instanceId: String,
    val bridgeRevision: String,
) {
    fun toDomain(bridge: SavedChatBridge): PiWorkspaceTarget {
        if (bridge.revision != bridgeRevision || !PiInstanceId.matches(instanceId) ||
            listOf(sessionId, generation, windowId, paneId).any(String::isBlank)) invalidProtocol()
        return PiWorkspaceTarget(bridge.endpoint, PaneTarget(SessionTarget(sessionId, generation), windowId, paneId),
            bridgeRevision, instanceId)
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class SavedChatListDto(val sessions: List<SavedChatDto>, val folder: String? = null) {
    fun toDomain(): SavedChatList.Available {
        if (sessions.any { it.key.isEmpty() } || sessions.distinctBy { it.key }.size != sessions.size) invalidProtocol()
        return SavedChatList.Available(sessions.map(SavedChatDto::toDomain), folder)
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class SavedChatDto(
    val key: String,
    val name: String? = null,
    val preview: String,
    val cwd: String,
    val lastActivity: String,
    val liveStatus: String,
) {
    fun toDomain() = SavedChat(key, name, preview, cwd, try {
        Instant.parse(lastActivity)
    } catch (_: DateTimeParseException) {
        invalidProtocol()
    }, when (liveStatus) {
        "open" -> true
        "unknown" -> false
        else -> invalidProtocol()
    })
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class SavedChatOutcomeDto(val state: String, val target: SavedChatTargetDto? = null) {
    fun toDomain(bridge: SavedChatBridge): SavedChatOutcome = when (state) {
        "verified" -> SavedChatOutcome.Verified(target?.toDomain(bridge) ?: invalidProtocol())
        "pending" -> SavedChatOutcome.Pending
        "uncertain" -> SavedChatOutcome.Uncertain
        else -> invalidProtocol()
    }
}
