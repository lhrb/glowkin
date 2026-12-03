package dev.lhrb.app.glowkin.features.connection.adapters.outbound.http

import android.util.JsonReader
import android.util.JsonToken
import dev.lhrb.app.glowkin.features.connection.domain.*
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI

private const val DraftAck = "X-Glowkin-Draft-Revision"
private const val ChatDetails = "X-Glowkin-Chat-Details"
private const val ChatUnread = "X-Glowkin-Pi-Unread"
private val UnreadToken = Regex("[0-9a-f]{64}")
private val DraftId = Regex("[0-9a-f]{32}")
private val PiSendEpoch = Regex("[0-9a-fA-F]{32}")

class HttpSnapshotTransport(private val timeoutMillis: Int = 3000) : SnapshotTransportPort {
    init { require(timeoutMillis > 0) }

    override fun fetch(endpoint: Endpoint): Snapshot {
        val connection = connection(endpoint, "/v1/connection/snapshot")
        try {
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-cache, no-store")
            if (connection.responseCode != 200) throw ConnectionFailure(ConnectionError.PROTOCOL)
            if (connection.contentType?.substringBefore(';')?.trim() != "application/json") {
                throw ConnectionFailure(ConnectionError.PROTOCOL)
            }
            val bytes = connection.inputStream.use { it.readBytesBounded() }
            return parse(bytes.toString(Charsets.UTF_8))
        } catch (failure: ConnectionFailure) {
            throw failure
        } catch (_: IOException) {
            throw ConnectionFailure(ConnectionError.UNREACHABLE)
        } finally {
            connection.disconnect()
        }
    }

    private fun mutate(endpoint: Endpoint, path: String, body: JSONObject): ChangeOutcome =
        when (postMutation(endpoint, path, body)) {
            204 -> ChangeOutcome.APPLIED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            in 400..499 -> ChangeOutcome.REJECTED
            else -> ChangeOutcome.UNCERTAIN
        }

    private fun postMutation(endpoint: Endpoint, path: String, body: JSONObject): Int {
        val connection = connection(endpoint, path)
        try {
            connection.postJson(body.toString().toByteArray(Charsets.UTF_8))
            return connection.responseCode
        } catch (_: IOException) {
            return -1
        } finally {
            connection.disconnect()
        }
    }

    private fun paneBody(target: PaneTarget): JSONObject =
        JSONObject().put("sessionId", target.session.id).put("generation", target.session.generation)
            .put("windowId", target.windowId).put("paneId", target.paneId)

    internal fun readPiChat(endpoint: Endpoint, target: PaneTarget, instanceId: String?, opening: Boolean = false): PiChatRead {
        val body = paneBody(target).put("instanceId", instanceId).toString().toByteArray(Charsets.UTF_8)
        val connection = connection(endpoint, "/v1/workspace/read-pi-chat")
        try {
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-cache, no-store")
            connection.setRequestProperty(ChatDetails, "1")
            if (opening) connection.setRequestProperty(ChatUnread, "1")
            connection.postJson(body)
            return when (connection.responseCode) {
                200 -> {
                    if (connection.contentType?.substringBefore(';')?.trim() != "application/json") return PiChatRead.Unavailable
                    val bytes = connection.inputStream.use { it.readBytesBounded(256 * 1024) }
                    val snapshot = parsePiChat(bytes.decodeToString(throwOnInvalidSequence = true))
                    val token = if (opening) connection.getHeaderField(ChatUnread)?.takeIf(UnreadToken::matches) else null
                    PiChatRead.Available(snapshot, token)
                }
                404 -> PiChatRead.Unsupported
                409 -> PiChatRead.Conflict
                410 -> PiChatRead.Exited
                else -> PiChatRead.Unavailable
            }
        } catch (_: IOException) {
            return PiChatRead.Unavailable
        } catch (_: ConnectionFailure) {
            return PiChatRead.Unavailable
        } catch (_: IllegalStateException) {
            return PiChatRead.Unavailable
        } finally {
            connection.disconnect()
        }
    }

    internal fun acknowledgePiUnread(endpoint: Endpoint, target: PaneTarget, revision: String, instanceId: String, token: String) {
        postMutation(endpoint, "/v1/workspace/ack-pi-unread", paneBody(target)
            .put("bridgeRevision", revision).put("instanceId", instanceId).put("token", token))
    }

    internal fun openDraftFeed(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, instanceId: String): DraftFeed {
        val request = paneBody(target).put("instanceId", instanceId).put("bridgeRevision", bridgeRevision)
        return DraftFeed(connection(endpoint, "/v1/workspace/stream-pi-draft"), request.toString().encodeToByteArray(), instanceId)
    }

    internal inner class DraftFeed(
        private val connection: HttpURLConnection,
        private val body: ByteArray,
        private val instanceId: String,
    ) {
        @Volatile private var closed = false

        fun close() {
            closed = true
            connection.disconnect()
        }

        /** Returns true only for an unsupported route, not a transient failure. */
        fun read(accept: (PiDraftFrame) -> Unit): Boolean {
            try {
                if (closed) return false
                connection.setRequestProperty("Accept", "application/x-ndjson")
                connection.postJson(body)
                if (connection.responseCode == 404) return true
                if (connection.responseCode != 200 || connection.contentType != "application/x-ndjson") return false
                BufferedInputStream(connection.inputStream).use { input ->
                    var previous: PiDraftFrame? = null
                    while (!closed) {
                        val line = ByteArrayOutputStream()
                        while (true) {
                            val byte = input.read()
                            if (byte == -1) return false
                            if (byte == 10) break
                            if (line.size() == 256 * 1024) invalidProtocol()
                            line.write(byte)
                        }
                        previous = parseDraftFrame(line.toByteArray().decodeToString(throwOnInvalidSequence = true), instanceId, previous)
                        if (!closed) accept(previous)
                    }
                }
            } catch (_: IOException) {
                // No replay; the caller must open a new baseline.
            } catch (_: ConnectionFailure) {
            } catch (_: IllegalStateException) {
            } finally {
                connection.disconnect()
            }
            return false
        }
    }

    private fun parseDraftFrame(body: String, instance: String, previous: PiDraftFrame?): PiDraftFrame =
        JsonReader(StringReader(body)).use { reader ->
            var id: String? = null
            var revision: String? = null
            var editable: Boolean? = null
            var sendable: Boolean? = null
            var text = previous?.text
            var textSeen = false
            reader.readFields { field ->
                when (field) {
                    "instanceId" -> id = reader.readString()
                    "draftRevision" -> revision = reader.readString()
                    "editable" -> editable = reader.nextBoolean()
                    "sendable" -> sendable = reader.nextBoolean()
                    "draft" -> {
                        textSeen = true
                        text = reader.readNullable { readString() }
                        if (text?.let(::isValidPiDraft) == false) invalidProtocol()
                    }
                    else -> invalidProtocol()
                }
            }
            if (id != instance || revision?.matches(DraftId) != true || reader.peek() != JsonToken.END_DOCUMENT ||
                (previous == null && !textSeen) || (text == null && (editable == true || sendable == true)) ||
                (sendable == true && editable != true)) invalidProtocol()
            PiDraftFrame(instance, checkNotNull(revision), text, editable ?: invalidProtocol(), sendable ?: invalidProtocol())
        }

    internal fun editLiveDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, edit: PiDraftSync.Flight): String? {
        val body = draftBody(target, bridgeRevision, edit.basis, edit.text).toString().encodeToByteArray()
        val connection = connection(endpoint, "/v1/workspace/edit-pi-draft")
        try {
            connection.setRequestProperty(DraftAck, "1")
            connection.postJson(body)
            if (connection.responseCode != 204) return null
            return connection.getHeaderField(DraftAck)?.takeIf(DraftId::matches)
        } catch (_: IOException) {
            return null
        } finally {
            connection.disconnect()
        }
    }

    internal fun editPiDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, edit: PiDraftEdit): ChangeOutcome =
        mutate(endpoint, "/v1/workspace/edit-pi-draft", draftBody(target, bridgeRevision, edit.basis, edit.text))

    internal fun sendPiDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, draft: PiSendDraft): PiSendOutcome =
        when (postMutation(endpoint, "/v1/workspace/send-pi-draft", draftBody(target, bridgeRevision, draft.basis, draft.basis.text))) {
            204 -> PiSendOutcome.HANDED_TO_PI
            403 -> PiSendOutcome.INPUT_DISABLED
            404 -> PiSendOutcome.UNSUPPORTED
            409 -> PiSendOutcome.REJECTED
            else -> PiSendOutcome.UNCERTAIN
        }

    private fun draftBody(target: PaneTarget, bridgeRevision: String, basis: PiDraftBasis, text: String): JSONObject =
        paneBody(target).put("instanceId", basis.instanceId).put("draftRevision", basis.revision)
            .put("text", text).put("bridgeRevision", bridgeRevision)

    private fun parsePiChat(body: String): PiChatSnapshot = JsonReader(StringReader(body)).use { reader ->
        reader.isLenient = false
        var instanceId: String? = null
        var revision: String? = null
        var draft: String? = null
        var draftSeen = false
        var messages: List<ChatMessage>? = null
        var subagents: List<String>? = null
        var subagentsSeen = false
        var activity: PiActivity? = null
        var queued: Boolean? = null
        var inputEnabled: Boolean? = null
        var sendEpoch: String? = null
        var model: String? = null
        var toolRuns = emptyList<PiToolRun>()
        reader.readFields { field ->
            when (field) {
                "instanceId" -> instanceId = reader.readString()
                "draftRevision" -> revision = reader.readString()
                "draft" -> {
                    draftSeen = true
                    draft = reader.readNullable { readString() }
                    if (draft?.let(::isValidPiDraft) == false) invalidProtocol()
                }
                "messages" -> messages = reader.readList { readChatMessage() }
                "subagents" -> {
                    subagentsSeen = true
                    subagents = reader.readNullable { readList { readString() } }
                }
                "activity" -> activity = when (reader.readString()) {
                    "idle" -> PiActivity.IDLE
                    "working" -> PiActivity.WORKING
                    "compacting" -> PiActivity.COMPACTING
                    "respond_on_pc" -> PiActivity.RESPOND_ON_PC
                    else -> invalidProtocol()
                }
                "queued" -> queued = reader.nextBoolean()
                "inputEnabled" -> inputEnabled = reader.nextBoolean()
                "sendEpoch" -> sendEpoch = reader.readString().takeIf { it.matches(PiSendEpoch) } ?: invalidProtocol()
                "model" -> model = reader.readString().takeIf { it.isNotBlank() && it.length <= 128 } ?: invalidProtocol()
                "toolRuns" -> toolRuns = reader.readList { readToolRun() }
                else -> reader.skipValue()
            }
        }
        if (!draftSeen || !subagentsSeen || reader.peek() != JsonToken.END_DOCUMENT) invalidProtocol()
        val conversation = messages ?: invalidProtocol()
        val ids = HashSet<String>()
        if (conversation.any { !ids.add(it.id) } || toolRuns.size > 20 || toolRuns.any { !ids.add(it.id) }) invalidProtocol()
        PiChatSnapshot(requireId(instanceId), requireId(revision), draft, conversation, subagents,
            activity ?: invalidProtocol(), queued ?: invalidProtocol(), inputEnabled ?: invalidProtocol(), sendEpoch, model, toolRuns)
    }

    private fun JsonReader.readChatMessage(): ChatMessage {
        var id: String? = null
        var role: ChatRole? = null
        var text: String? = null
        var tool: String? = null
        var textComplete = true
        var toolState: PiToolState? = null
        readFields { field ->
            when (field) {
                "id" -> id = readString()
                "role" -> role = when (readString()) {
                    "user" -> ChatRole.USER
                    "assistant" -> ChatRole.ASSISTANT
                    "tool" -> ChatRole.TOOL
                    else -> invalidProtocol()
                }
                "text" -> text = readString()
                "tool" -> tool = readNullable { readString() }
                "textComplete" -> textComplete = nextBoolean()
                "toolState" -> toolState = readToolState()
                else -> skipValue()
            }
        }
        if (toolState != null && (role != ChatRole.TOOL || toolState == PiToolState.RUNNING)) invalidProtocol()
        return ChatMessage(requireId(id), role ?: invalidProtocol(), requireString(text), tool, textComplete, toolState)
    }

    private fun JsonReader.readToolRun(): PiToolRun {
        var id: String? = null
        var tool: String? = null
        var state: PiToolState? = null
        readFields { field ->
            when (field) {
                "id" -> id = readString()
                "tool" -> tool = readString().takeIf { it.isNotBlank() && it.length <= 128 } ?: invalidProtocol()
                "state" -> state = readToolState()
                else -> skipValue()
            }
        }
        return PiToolRun(requireId(id), requireString(tool), state ?: invalidProtocol())
    }

    private fun JsonReader.readToolState(): PiToolState = when (readString()) {
        "running" -> PiToolState.RUNNING
        "finished" -> PiToolState.FINISHED
        "failed" -> PiToolState.FAILED
        else -> invalidProtocol()
    }

    private inline fun <T> JsonReader.readNullable(read: JsonReader.() -> T): T? =
        if (peek() == JsonToken.NULL) { nextNull(); null } else read(this)

    private inline fun <T> JsonReader.readList(read: JsonReader.() -> T): List<T> {
        beginArray()
        val items = buildList { while (hasNext()) add(read(this@readList)) }
        endArray()
        return items
    }

    private fun invalidProtocol(): Nothing = throw ConnectionFailure(ConnectionError.PROTOCOL)

    private fun HttpURLConnection.postJson(body: ByteArray) {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        // Streaming disables HttpURLConnection's transparent replay of a buffered POST.
        setFixedLengthStreamingMode(body.size)
        outputStream.use { it.write(body) }
    }

    private fun connection(endpoint: Endpoint, path: String): HttpURLConnection {
        val url = URI("http", null, endpoint.host, endpoint.port, path, null, null).toURL()
        return (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = timeoutMillis
            readTimeout = timeoutMillis
        }
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int = 65536): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (true) {
            val size = read(buffer)
            if (size < 0) return output.toByteArray()
            if (output.size() + size > limit) throw ConnectionFailure(ConnectionError.PROTOCOL)
            output.write(buffer, 0, size)
        }
    }

    private fun parse(body: String): Snapshot {
        try {
            JsonReader(StringReader(body)).use { reader ->
                reader.isLenient = false
                var versionSeen = false
                var revision: String? = null
                var workspace: Workspace? = null
                var paneInputEnabledSeen = false
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "protocolVersion" -> {
                            if (versionSeen || reader.peek() != JsonToken.NUMBER || reader.nextString() != "1") {
                                throw ConnectionFailure(ConnectionError.PROTOCOL)
                            }
                            versionSeen = true
                        }
                        "revision" -> {
                            if (revision != null || reader.peek() != JsonToken.STRING) throw ConnectionFailure(ConnectionError.PROTOCOL)
                            revision = reader.nextString()
                        }
                        "workspace" -> {
                            if (workspace != null) throw ConnectionFailure(ConnectionError.PROTOCOL)
                            workspace = reader.readWorkspace()
                        }
                        "paneInputEnabled" -> {
                            if (paneInputEnabledSeen || reader.peek() != JsonToken.BOOLEAN) {
                                throw ConnectionFailure(ConnectionError.PROTOCOL)
                            }
                            paneInputEnabledSeen = true
                            reader.nextBoolean() // Validate the legacy v1 field without using it for chat.
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (!versionSeen || revision.isNullOrEmpty() || reader.peek() != JsonToken.END_DOCUMENT) {
                    throw ConnectionFailure(ConnectionError.PROTOCOL)
                }
                return Snapshot(revision, workspace)
            }
        } catch (failure: ConnectionFailure) {
            throw failure
        } catch (_: IOException) {
            throw ConnectionFailure(ConnectionError.PROTOCOL)
        } catch (_: IllegalStateException) {
            throw ConnectionFailure(ConnectionError.PROTOCOL)
        }
    }

    private fun JsonReader.readWorkspace(): Workspace {
        var status: String? = null
        var session: Workspace.Ready? = null
        readFields { field ->
            when (field) {
                "status" -> status = readString()
                "session" -> session = readSession()
                else -> skipValue()
            }
        }
        return when (status) {
            "ready" -> session ?: throw ConnectionFailure(ConnectionError.PROTOCOL)
            "no_session" -> Workspace.NoSession
            "multiple_sessions" -> Workspace.MultipleSessions
            "unavailable" -> Workspace.Unavailable
            else -> throw ConnectionFailure(ConnectionError.PROTOCOL)
        }
    }

    private fun JsonReader.readSession(): Workspace.Ready {
        var id: String? = null
        var generation: String? = null
        var name: String? = null
        var windows: List<WorkspaceWindow>? = null
        readFields { field ->
            when (field) {
                "id" -> id = readString()
                "generation" -> generation = readString()
                "name" -> name = readString()
                "windows" -> {
                    beginArray()
                    windows = buildList { while (hasNext()) add(readWindow()) }
                    endArray()
                }
                else -> skipValue()
            }
        }
        return Workspace.Ready(SessionTarget(requireId(id), requireId(generation)), requireString(name),
            windows ?: throw ConnectionFailure(ConnectionError.PROTOCOL))
    }

    private fun JsonReader.readWindow(): WorkspaceWindow {
        var id: String? = null
        var name: String? = null
        var paneId: String? = null
        var folder: WorkspaceFolder? = null
        var activity: PaneActivity? = null
        var unread = false
        readFields { field ->
            when (field) {
                "id" -> id = readString()
                "name" -> name = readString()
                "paneId" -> paneId = requireId(readString())
                "folder" -> folder = readFolder()
                "activity" -> activity = readPaneActivity()
                "unread" -> if (peek() == JsonToken.BOOLEAN) unread = nextBoolean() else skipValue()
                else -> skipValue()
            }
        }
        return WorkspaceWindow(requireId(id), requireString(name), paneId, folder, activity.takeIf { paneId != null }, unread)
    }

    private fun JsonReader.readPaneActivity(): PaneActivity? {
        if (peek() != JsonToken.STRING) {
            skipValue()
            return null
        }
        return when (nextString()) {
            "busy" -> PaneActivity.BUSY
            "idle" -> PaneActivity.IDLE
            "done" -> PaneActivity.DONE
            "needs_input" -> PaneActivity.NEEDS_INPUT
            "permission" -> PaneActivity.PERMISSION
            else -> null
        }
    }

    private fun JsonReader.readFolder(): WorkspaceFolder? {
        // Invalid optional metadata should not hide the window or change pane eligibility.
        if (peek() != JsonToken.BEGIN_OBJECT) {
            skipValue()
            return null
        }
        var key: String? = null
        var name: String? = null
        val seen = mutableSetOf<String>()
        var valid = true
        beginObject()
        while (hasNext()) {
            val field = nextName()
            if (!seen.add(field)) valid = false
            when {
                field == "key" && peek() == JsonToken.STRING -> key = nextString()
                field == "name" && peek() == JsonToken.STRING -> name = nextString()
                else -> skipValue()
            }
        }
        endObject()
        if (!valid || key.isNullOrEmpty() || name.isNullOrBlank()) return null
        if (name != "/" && '/' in name) return null
        return WorkspaceFolder(key, name)
    }

    private inline fun JsonReader.readFields(read: (String) -> Unit) {
        val seen = mutableSetOf<String>()
        beginObject()
        while (hasNext()) {
            val field = nextName()
            if (!seen.add(field)) throw ConnectionFailure(ConnectionError.PROTOCOL)
            read(field)
        }
        endObject()
    }

    private fun JsonReader.readString(): String {
        if (peek() != JsonToken.STRING) throw ConnectionFailure(ConnectionError.PROTOCOL)
        return nextString()
    }

    private fun requireString(value: String?): String = value ?: throw ConnectionFailure(ConnectionError.PROTOCOL)

    private fun requireId(value: String?): String =
        value?.takeIf { it.isNotEmpty() } ?: throw ConnectionFailure(ConnectionError.PROTOCOL)
}
