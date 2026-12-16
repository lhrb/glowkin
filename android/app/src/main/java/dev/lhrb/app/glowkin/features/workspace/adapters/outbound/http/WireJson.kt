package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.regex.Pattern

internal class WireProtocolException : IOException("Invalid bridge response")
internal fun invalidProtocol(): Nothing = throw WireProtocolException()

internal enum class WireShape {
    SNAPSHOT, WORKSPACE, SESSION, PANES, PANE, FOLDER, CHAT, MESSAGES, MESSAGE, TOOL_RUNS, TOOL_RUN,
    WORK, WORK_TOOL, SUBAGENTS, SUBAGENT, DRAFT, COMMANDS, COMMAND_ITEMS, COMMAND, GIT_CHANGES, GIT_FILES, GIT_FILE,
    HISTORY, HISTORY_NODES, HISTORY_NODE, HISTORY_NAVIGATION, MODEL_SETTINGS, MODELS, MODEL, PROJECT_FOLDERS, PROJECT_FOLDER_ITEMS, PROJECT_FOLDER, SAVED_CHATS, SAVED_CHAT_ITEMS, SAVED_CHAT, SAVED_OUTCOME, SAVED_TARGET, OTHER;

    fun child(field: String): WireShape = when {
        this == SAVED_CHATS && field == "sessions" -> SAVED_CHAT_ITEMS
        this == SAVED_OUTCOME && field == "target" -> SAVED_TARGET
        this == PROJECT_FOLDERS && field == "folders" -> PROJECT_FOLDER_ITEMS
        this == SNAPSHOT && field == "workspace" -> WORKSPACE
        this == WORKSPACE && field == "session" -> SESSION
        this == SESSION && field == "panes" -> PANES
        this == PANE && field == "folder" -> FOLDER
        this == CHAT && field == "messages" -> MESSAGES
        this == CHAT && field == "toolRuns" -> TOOL_RUNS
        this == CHAT && field == "work" -> WORK
        this == WORK && field == "tool" -> WORK_TOOL
        this == WORK && field == "subagents" -> SUBAGENTS
        this == COMMANDS && field == "commands" -> COMMAND_ITEMS
        this == GIT_CHANGES && field == "files" -> GIT_FILES
        this == HISTORY && field == "nodes" -> HISTORY_NODES
        this == HISTORY && field == "navigation" -> HISTORY_NAVIGATION
        this == MODEL_SETTINGS && field == "models" -> MODELS
        this == MODEL_SETTINGS && field == "model" -> MODEL
        else -> OTHER
    }

    fun item(): WireShape = when (this) {
        SAVED_CHAT_ITEMS -> SAVED_CHAT
        PROJECT_FOLDER_ITEMS -> PROJECT_FOLDER
        PANES -> PANE
        MESSAGES -> MESSAGE
        TOOL_RUNS -> TOOL_RUN
        SUBAGENTS -> SUBAGENT
        COMMAND_ITEMS -> COMMAND
        GIT_FILES -> GIT_FILE
        HISTORY_NODES -> HISTORY_NODE
        MODELS -> MODEL
        else -> OTHER
    }

    fun checksDuplicate(field: String): Boolean = when (this) {
        SNAPSHOT -> field in SnapshotFields
        OTHER -> false
        else -> true
    }

    fun forbidsNull(field: String): Boolean = when (this) {
        SNAPSHOT -> field == "workspace" || field == "paneInputEnabled"
        WORKSPACE -> field == "session"
        PANE -> field == "paneId" || field == "windowId" || field == "name" || field == "eligible"
        CHAT -> field == "sendEpoch" || field == "model" || field == "stopRevision" || field == "work"
        MESSAGE -> field == "toolState" || field == "outcome"
        WORK -> field == "tool" || field == "promptTitle" || field == "subagents"
        WORK_TOOL -> field == "target"
        SUBAGENT -> field in SubagentNonNullFields
        HISTORY -> field == "navigation"
        else -> false
    }
}

private val SnapshotFields = setOf("protocolVersion", "revision", "workspace", "paneInputEnabled", "startAgentEnabled", "terminalInputEnabled", "openProjectEnabled", "closePaneEnabled", "resumeSavedChat")
private val SubagentNonNullFields = setOf("task", "toolUses", "stopReason", "turnsUsed", "turnLimit", "waitingForAnswer")
private val JsonToken = Pattern.compile(
    """\G[ \r\n\t]*(("(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*+")(?:[ \r\n\t]*(:))?|[{}\[\],]|(?:true|false|null|-?(?:0|[1-9][0-9]*+)(?:\.[0-9]++)?(?:[eE][+-]?[0-9]++)?)(?=[\],} \r\n\t]|\z))""",
)

private enum class Next { FIELD_OR_END, FIELD, VALUE_OR_END, VALUE, COMMA_OR_END }

private val FieldPositions = setOf(Next.FIELD, Next.FIELD_OR_END)
private val EndPositions = setOf(Next.COMMA_OR_END, Next.FIELD_OR_END, Next.VALUE_OR_END)

private class Scope(val shape: WireShape, val start: Int, val array: Boolean) {
    val seen = mutableSetOf<String>()
    var next = if (array) Next.VALUE_OR_END else Next.FIELD_OR_END
    var pending: String? = null
    var discard = false
}

/** Check syntax even in ignored subtrees, and enforce v1's duplicate policy before binding DTOs. */
internal fun Json.checkWireJson(raw: String, shape: WireShape): String {
    val body = raw.removePrefix("\uFEFF")
    val scopes = ArrayDeque<Scope>()
    val discarded = mutableListOf<IntRange>()
    val matcher = JsonToken.matcher(body)
    var end = 0
    var rootSeen = false
    while (matcher.find()) {
        end = matcher.end()
        val token = matcher.group(1)
        val scope = scopes.lastOrNull()
        if (matcher.group(3) != null) {
            if (scope == null || scope.next !in FieldPositions) invalidProtocol()
            val key = decodeFromString<String>(matcher.group(2))
            if (scope.shape.checksDuplicate(key) && !scope.seen.add(key)) {
                // Ambiguous optional folder metadata must not hide an otherwise valid pane.
                if (scope.shape != WireShape.FOLDER) invalidProtocol()
                scope.discard = true
            }
            scope.pending = key
            scope.next = Next.VALUE
            continue
        }
        if (token == "}" || token == "]") {
            if (scope == null || scope.array != (token == "]") || scope.next !in EndPositions) invalidProtocol()
            scopes.removeLast()
            if (scope.discard) discarded += scope.start until end
            continue
        }
        if (token == ",") {
            if (scope == null || scope.next != Next.COMMA_OR_END) invalidProtocol()
            scope.next = if (scope.array) Next.VALUE else Next.FIELD
            continue
        }
        val field = scope?.pending
        if (scope == null) {
            if (rootSeen) invalidProtocol()
            rootSeen = true
        } else {
            if (scope.next != Next.VALUE && scope.next != Next.VALUE_OR_END) invalidProtocol()
            scope.pending = null
            scope.next = Next.COMMA_OR_END
        }
        when (token) {
            "{", "[" -> {
                val child = when {
                    scope == null -> shape
                    scope.array -> scope.shape.item()
                    field != null -> scope.shape.child(field)
                    else -> WireShape.OTHER
                }
                scopes.addLast(Scope(child, matcher.start(1), array = token == "["))
            }
            "null" -> if (field != null && scope.shape.forbidsNull(field)) invalidProtocol()
        }
    }
    if (!rootSeen || scopes.isNotEmpty() || (end until body.length).any { body[it] !in " \t\r\n" }) invalidProtocol()
    if (discarded.isEmpty()) return body
    return StringBuilder(body).apply {
        for (range in discarded.asReversed()) replace(range.first, range.last + 1, "{}")
    }.toString()
}
