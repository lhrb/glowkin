@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The bridge expects a flat target. Optional request keys are omitted, not encoded as null.
@Serializable
internal data class PaneRequest(
    val sessionId: String,
    val generation: String,
    val windowId: String,
    val paneId: String,
    val instanceId: String? = null,
    val bridgeRevision: String? = null,
    val draftRevision: String? = null,
    val text: String? = null,
    val token: String? = null,
    val commandRevision: String? = null,
    val name: String? = null,
    val arguments: String? = null,
    val stopRevision: String? = null,
    val revision: String? = null,
    val paths: List<String>? = null,
    val message: String? = null,
    val nodeId: String? = null,
    val summarize: Boolean? = null,
    val operationId: String? = null,
    val change: PiModelChoiceDto? = null,
    val input: TerminalInputDto? = null,
)

@Serializable
internal data class ClosePaneRequest(
    val sessionId: String,
    val generation: String,
    val windowId: String,
    val paneId: String,
    val bridgeRevision: String,
    val mode: String,
    val closesWindow: Boolean,
    val instanceId: String? = null,
)

@Serializable
internal data class TerminalInputDto(val command: String? = null, val key: String? = null)

@Serializable
@JsonIgnoreUnknownKeys
internal data class GitChangesDto(
    val worktree: String,
    val branch: String,
    val revision: String,
    val files: List<GitChangedFileDto>,
) {
    fun toDomain(): GitChangesSnapshot {
        if (revision.isEmpty() || files.any { it.path.isEmpty() } || files.distinctBy { it.path }.size != files.size) invalidProtocol()
        return GitChangesSnapshot(worktree, branch, revision, files.map { GitChangedFile(it.path, it.diffLines) })
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class GitChangedFileDto(val path: String, val diffLines: List<String>)

@Serializable
@JsonIgnoreUnknownKeys
internal data class SnapshotDto(
    val protocolVersion: JsonPrimitive,
    val revision: String,
    val workspace: WorkspaceDto? = null,
    val paneInputEnabled: JsonElement? = null,
    val startAgentEnabled: JsonElement = JsonPrimitive(false),
    val terminalInputEnabled: JsonElement = JsonPrimitive(false),
    val openProjectEnabled: JsonElement = JsonPrimitive(false),
    val closePaneEnabled: JsonElement = JsonPrimitive(false),
    val resumeSavedChat: JsonElement = JsonPrimitive(false),
) {
    fun toDomain(): Snapshot {
        if (protocolVersion.isString || protocolVersion.content != "1") invalidProtocol()
        paneInputEnabled?.strictBoolean() // Legacy v1 capability, not a chat input policy.
        return Snapshot(
            revision.requireId(), workspace?.toDomain(), startAgentEnabled.strictBoolean(),
            terminalInputEnabled.strictBoolean(), openProjectEnabled.strictBoolean(), closePaneEnabled.strictBoolean(),
            resumeSavedChat.strictBoolean(),
        )
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class WorkspaceDto(val status: String, val session: SessionDto? = null) {
    fun toDomain(): Workspace {
        val mapped = session?.toDomain()
        return when (status) {
            "ready" -> mapped ?: invalidProtocol()
            "no_session" -> Workspace.NoSession
            "multiple_sessions" -> Workspace.MultipleSessions
            "unavailable" -> Workspace.Unavailable
            else -> invalidProtocol()
        }
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class SessionDto(val id: String, val generation: String, val name: String, val panes: List<PaneDto>) {
    fun toDomain() = Workspace.Ready(SessionTarget(id.requireId(), generation.requireId()), name, panes.map(PaneDto::toDomain))
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class PaneDto(
    val windowId: String,
    val name: String? = null,
    val paneId: String,
    val eligible: JsonElement = JsonPrimitive(true),
    val folder: JsonElement? = null,
    val activity: JsonElement? = null,
    val unread: JsonElement? = null,
    val mode: JsonElement? = null,
    val topic: JsonElement? = null,
    val workingDirectory: JsonElement? = null,
    val piInstanceId: JsonElement? = null,
) {
    fun toDomain(): WorkspacePane {
        val paneMode = mode.toPaneMode()
        return WorkspacePane(
            windowId.requireTmuxId('@'), name?.takeIf(String::isNotBlank), paneId.requireTmuxId('%'), folder.toFolder(),
            activity.toActivity(), unread?.booleanOrNull() ?: false,
            mode = paneMode, topic = topic.stringOrNull(), eligible = eligible.strictBoolean(),
            workingDirectory = if (paneMode == PaneMode.TERMINAL) workingDirectory.toWorkingDirectory() else null,
            piInstanceId = if (paneMode == PaneMode.PI) piInstanceId.stringOrNull()?.takeIf(PiInstanceId::matches) else null,
        )
    }
}

private fun JsonElement?.toWorkingDirectory(): String? = stringOrNull()?.takeIf { path ->
    path.startsWith('/') && path.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
}

private fun String.requireTmuxId(prefix: Char) =
    takeIf { length > 1 && first() == prefix && drop(1).all { it in '0'..'9' } } ?: invalidProtocol()

private fun JsonElement?.toPaneMode(): PaneMode = when (stringOrNull()) {
    "terminal" -> PaneMode.TERMINAL
    "pi" -> PaneMode.PI
    else -> PaneMode.UNKNOWN
}

private fun JsonElement?.toFolder(): WorkspaceFolder? {
    val folder = this as? JsonObject ?: return null
    val key = folder["key"].stringOrNull()?.takeIf(String::isNotEmpty) ?: return null
    val name = folder["name"].stringOrNull()?.takeIf { it.isNotBlank() && (it == "/" || '/' !in it) } ?: return null
    return WorkspaceFolder(key, name)
}

private fun JsonElement?.toActivity(): PaneActivity? = when (stringOrNull()) {
    "busy" -> PaneActivity.BUSY
    "idle" -> PaneActivity.IDLE
    "done" -> PaneActivity.DONE
    "needs_input" -> PaneActivity.NEEDS_INPUT
    "permission" -> PaneActivity.PERMISSION
    else -> null
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class ChatDto(
    val instanceId: String,
    val draftRevision: String,
    val draft: String?,
    val messages: List<MessageDto>,
    val subagents: List<String>?,
    val activity: ChatActivityDto,
    val queued: JsonElement,
    val inputEnabled: JsonElement,
    val sendEpoch: String? = null,
    val model: String? = null,
    val toolRuns: List<ToolRunDto> = emptyList(),
    val stopRevision: String? = null,
    val work: ChatWorkDto? = null,
) {
    fun toDomain(): PiChatSnapshot {
        if (draft?.let(::isValidPiDraft) == false || sendEpoch?.let(SendEpoch::matches) == false ||
            stopRevision?.let(StopRevision::matches) == false || toolRuns.size > 20) {
            invalidProtocol()
        }
        val conversation = messages.map(MessageDto::toDomain)
        val runs = toolRuns.map(ToolRunDto::toDomain)
        val ids = HashSet<String>()
        if (conversation.any { !ids.add(it.id) } || runs.any { !ids.add(it.id) }) invalidProtocol()
        return PiChatSnapshot(
            instanceId.requireId(), draftRevision.requireId(), draft, conversation, subagents, activity.domain,
            queued.strictBoolean(), inputEnabled.strictBoolean(), sendEpoch, model?.requireLabel(), runs, stopRevision,
            work?.toDomain(),
        )
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class MessageDto(
    val id: String,
    val role: ChatRoleDto,
    val text: String,
    val tool: String? = null,
    val textComplete: JsonElement = JsonPrimitive(true),
    val toolState: ToolStateDto? = null,
    val outcome: AssistantOutcomeDto? = null,
) {
    fun toDomain(): ChatMessage {
        if (toolState != null && (role != ChatRoleDto.TOOL || toolState == ToolStateDto.RUNNING)) invalidProtocol()
        if (outcome != null && role != ChatRoleDto.ASSISTANT) invalidProtocol()
        return ChatMessage(id.requireId(), role.domain, text, tool, textComplete.strictBoolean(), toolState?.domain, outcome?.domain)
    }
}

@Serializable
internal enum class AssistantOutcomeDto(val domain: PiAssistantOutcome) {
    @SerialName("limit") LIMIT(PiAssistantOutcome.LIMIT),
    @SerialName("error") ERROR(PiAssistantOutcome.ERROR),
    @SerialName("aborted") ABORTED(PiAssistantOutcome.ABORTED),
    @SerialName("truncated") TRUNCATED(PiAssistantOutcome.TRUNCATED),
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class ChatWorkDto(
    val tool: CurrentToolDto? = null,
    val promptTitle: JsonElement? = null,
    val subagents: List<SubagentDto>? = null,
) {
    fun toDomain(): PiChatWork {
        val progress = subagents?.let { rows ->
            if (rows.size > 12) invalidProtocol()
            val ids = HashSet<String>()
            var sawTerminal = false
            rows.map { row ->
                val agent = row.toDomain()
                if (!ids.add(agent.id) || (agent.state.active && sawTerminal)) invalidProtocol()
                if (!agent.state.active) sawTerminal = true
                agent
            }
        }
        return PiChatWork(tool?.toDomain(), promptTitle?.strictActivityLabel(), progress)
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class CurrentToolDto(val name: JsonElement, val target: JsonElement? = null) {
    fun toDomain(): PiCurrentTool {
        val toolName = name.strictActivityLabel()
        val basename = target?.strictActivityLabel()
        if (basename != null && (toolName !in FileTools || basename in NonFileBasenames ||
            basename.any { it == '/' || it == '\\' || it == ':' })) invalidProtocol()
        return PiCurrentTool(toolName, basename)
    }
}

private val FileTools = setOf("read", "edit", "write")
private val NonFileBasenames = setOf("", ".", "..")

@Serializable
@JsonIgnoreUnknownKeys
internal data class SubagentDto(
    val id: JsonElement,
    val type: JsonElement,
    val task: JsonElement? = null,
    val state: SubagentStateDto,
    val toolUses: JsonElement? = null,
    val stopReason: SubagentStopReasonDto? = null,
    val turnsUsed: JsonElement? = null,
    val turnLimit: JsonElement? = null,
    val waitingForAnswer: JsonElement? = null,
) {
    fun toDomain(): PiSubagent = try {
        PiSubagent(
            id.strictActivityLabel(), type.strictActivityLabel(), task?.strictActivityLabel(160), state.domain,
            toolUses?.let { it.strictInt().takeIf { uses -> uses in 0..1_000_000 } ?: invalidProtocol() },
            stopReason?.domain, turnsUsed?.strictInt(), turnLimit?.strictInt(), waitingForAnswer?.strictBoolean() ?: false,
        )
    } catch (_: IllegalArgumentException) {
        invalidProtocol()
    }
}

@Serializable
internal enum class SubagentStateDto(val domain: PiSubagentState) {
    @SerialName("queued") QUEUED(PiSubagentState.QUEUED),
    @SerialName("running") RUNNING(PiSubagentState.RUNNING),
    @SerialName("completed") COMPLETED(PiSubagentState.COMPLETED),
    @SerialName("stopped") STOPPED(PiSubagentState.STOPPED),
    @SerialName("failed") FAILED(PiSubagentState.FAILED),
}

@Serializable
internal enum class SubagentStopReasonDto(val domain: PiSubagentStopReason) {
    @SerialName("turnLimit") TURN_LIMIT(PiSubagentStopReason.TURN_LIMIT),
    @SerialName("cancelled") CANCELLED(PiSubagentStopReason.CANCELLED),
    @SerialName("failed") FAILED(PiSubagentStopReason.FAILED),
}

private fun JsonElement.strictInt(): Int =
    (this as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.content?.toIntOrNull() ?: invalidProtocol()

private fun JsonElement.strictActivityLabel(limit: Int = 128): String {
    val label = stringOrNull() ?: invalidProtocol()
    if (label.length > limit) invalidProtocol()
    var index = 0
    while (index < label.length) {
        val codePoint = label.codePointAt(index)
        when (Character.getType(codePoint)) {
            Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.SURROGATE.toInt(),
            Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> invalidProtocol()
        }
        index += Character.charCount(codePoint)
    }
    return label
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class ToolRunDto(val id: String, val tool: String, val state: ToolStateDto) {
    fun toDomain() = PiToolRun(id.requireId(), tool.requireLabel(), state.domain)
}

@Serializable
internal enum class ChatActivityDto(val domain: PiActivity) {
    @SerialName("idle") IDLE(PiActivity.IDLE),
    @SerialName("working") WORKING(PiActivity.WORKING),
    @SerialName("compacting") COMPACTING(PiActivity.COMPACTING),
    @SerialName("respond_on_pc") RESPOND_ON_PC(PiActivity.RESPOND_ON_PC),
}

@Serializable
internal enum class ChatRoleDto(val domain: ChatRole) {
    @SerialName("user") USER(ChatRole.USER),
    @SerialName("assistant") ASSISTANT(ChatRole.ASSISTANT),
    @SerialName("tool") TOOL(ChatRole.TOOL),
}

@Serializable
internal enum class ToolStateDto(val domain: PiToolState) {
    @SerialName("running") RUNNING(PiToolState.RUNNING),
    @SerialName("finished") FINISHED(PiToolState.FINISHED),
    @SerialName("failed") FAILED(PiToolState.FAILED),
}

// An omitted delta field retains the previous text; JSON null clears it.
private val DraftOmitted = JsonObject(emptyMap())

@Serializable
internal data class DraftFrameDto(
    val instanceId: String,
    val draftRevision: String,
    val editable: JsonElement,
    val sendable: JsonElement,
    val draft: JsonElement = DraftOmitted,
) {
    fun toDomain(instance: String, previous: PiDraftFrame?): PiDraftFrame {
        val canEdit = editable.strictBoolean()
        val canSend = sendable.strictBoolean()
        val text = when {
            draft === DraftOmitted -> (previous ?: invalidProtocol()).text
            draft === JsonNull -> null
            else -> draft.stringOrNull()?.takeIf(::isValidPiDraft) ?: invalidProtocol()
        }
        if (instanceId != instance || !DraftId.matches(draftRevision) ||
            (text == null && (canEdit || canSend)) || (canSend && !canEdit)) invalidProtocol()
        return PiDraftFrame(instance, draftRevision, text, canEdit, canSend)
    }
}

internal val DraftId = Regex("[0-9a-f]{32}")
private val StopRevision = Regex("[0-9a-f]{32}")
private val SendEpoch = Regex("[0-9a-fA-F]{32}")
private fun String.requireId() = takeIf(String::isNotEmpty) ?: invalidProtocol()
private fun String.requireLabel() = takeIf { it.isNotBlank() && it.length <= 128 } ?: invalidProtocol()
private fun JsonElement?.stringOrNull() = (this as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
private fun JsonElement.booleanOrNull(): Boolean? = when ((this as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.content) {
    "true" -> true
    "false" -> false
    else -> null
}
private fun JsonElement.strictBoolean() = booleanOrNull() ?: invalidProtocol()

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiCommandCatalogDto(val commandRevision: String, val commands: List<PiCommandDto>) {
    fun toDomain(): PiCommandCatalog {
        if (!CommandRevision.matches(commandRevision) || commands.size > 128) invalidProtocol()
        val names = HashSet<String>()
        val catalog = commands.map { command ->
            if (!names.add(command.name)) invalidProtocol()
            command.toDomain()
        }
        return PiCommandCatalog(commandRevision, catalog)
    }
}

@Serializable
@JsonIgnoreUnknownKeys
internal data class PiCommandDto(val name: String, val kind: String, val description: String) {
    fun toDomain(): PiCommand {
        val commandKind = when (kind) {
            "prompt" -> PiCommandKind.PROMPT
            "skill" -> PiCommandKind.SKILL
            else -> invalidProtocol()
        }
        if (!CommandName.matches(name) || name in BuiltInCommands ||
            description.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } ||
            !Charsets.UTF_8.newEncoder().canEncode(description) || description.toByteArray(Charsets.UTF_8).size > 512) {
            invalidProtocol()
        }
        return PiCommand(name, commandKind, description)
    }
}

private val CommandRevision = Regex("[0-9a-f]{32}")
private val CommandName = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
private val BuiltInCommands = setOf("new", "resume", "tree")
