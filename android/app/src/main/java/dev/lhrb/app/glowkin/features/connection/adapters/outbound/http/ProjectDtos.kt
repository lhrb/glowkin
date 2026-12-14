@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.lhrb.app.glowkin.features.connection.adapters.outbound.http

import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class ProjectFoldersRequest(val folderId: String)

@Serializable
internal data class OpenProjectRequest(val folderId: String, val sessionId: String, val generation: String)

@Serializable
@JsonIgnoreUnknownKeys
internal data class ProjectFoldersDto(val folders: List<ProjectFolderDto>) {
    fun toDomain(): List<ProjectFolder> {
        if (folders.size > 512) invalidProtocol()
        val ids = HashSet<String>()
        return folders.map { row ->
            val id = row.id.requireString()
            if (id.isEmpty() || !id.isProjectFolderId() || !ids.add(id)) invalidProtocol()
            ProjectFolder(id, row.name.requireString())
        }
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class ProjectFolderDto(val id: JsonElement, val name: JsonElement)

internal fun String.isProjectFolderId(): Boolean = length <= 4096 &&
    Charsets.UTF_8.newEncoder().canEncode(this) && encodeToByteArray().size <= 4096

private fun JsonElement.requireString(): String =
    (this as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content ?: invalidProtocol()
