package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dagger.hilt.android.scopes.ViewModelScoped
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionFailure
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.ports.SnapshotTransportPort
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Response

private val UnreadToken = Regex("[0-9a-f]{64}")

// Bridge operations share one HTTP client per ViewModel.
@ViewModelScoped
internal class HttpSnapshotTransport @Inject constructor(private val http: BridgeHttp) : SnapshotTransportPort {
    private val api = http.api

    // The existing workers own ordering and invalidation. Only this adapter bridges their blocking ports to Retrofit.
    override fun fetch(endpoint: Endpoint): Snapshot = try {
        runBlocking {
            val response = api.snapshot(endpoint.url("v1/connection/snapshot")).discardError()
            if (response.code() != 200) invalidProtocol()
            response.body()?.toDomain() ?: invalidProtocol()
        }
    } catch (_: WireProtocolException) {
        throw ConnectionFailure(ConnectionError.PROTOCOL)
    } catch (_: SerializationException) {
        throw ConnectionFailure(ConnectionError.PROTOCOL)
    } catch (_: IOException) {
        throw ConnectionFailure(ConnectionError.UNREACHABLE)
    }

    fun readTerminal(endpoint: Endpoint, target: PaneTarget): TerminalRead = try {
        runBlocking {
            val response = api.readTerminal(endpoint.workspaceUrl("read-pane"), target.request(null)).discardError()
            when (response.code()) {
                200 -> TerminalRead.Output(response.body() ?: invalidProtocol())
                423 -> TerminalRead.PiDetected
                409 -> TerminalRead.TargetUnavailable
                else -> TerminalRead.Unavailable
            }
        }
    } catch (_: IOException) {
        TerminalRead.Unavailable
    }

    fun sendTerminalCommand(endpoint: Endpoint, target: PaneTarget, text: String): ChangeOutcome =
        sendTerminalInput(endpoint, target, TerminalInputDto(command = text))

    fun sendTerminalKey(endpoint: Endpoint, target: PaneTarget, key: TerminalInputKey): ChangeOutcome =
        sendTerminalInput(endpoint, target, TerminalInputDto(key = key.name.lowercase().replace('_', '-')))

    private fun sendTerminalInput(endpoint: Endpoint, target: PaneTarget, input: TerminalInputDto): ChangeOutcome =
        when (mutate { api.sendTerminalInput(endpoint.workspaceUrl("send-input"), target.request(null).copy(input = input)) }?.code()) {
            204 -> ChangeOutcome.APPLIED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            in 400..499 -> ChangeOutcome.REJECTED
            else -> ChangeOutcome.UNCERTAIN
        }

    fun readPiChat(endpoint: Endpoint, target: PaneTarget, instanceId: String?, opening: Boolean = false): PiChatRead = try {
        runBlocking {
            val response = api.readChat(endpoint.workspaceUrl("read-pi-chat"), target.request(instanceId), "1".takeIf { opening })
                .discardError()
            when (response.code()) {
                200 -> {
                    val chat = response.body()?.toDomain() ?: invalidProtocol()
                    val token = response.headers()[ChatUnread]?.takeIf { opening && UnreadToken.matches(it) }
                    PiChatRead.Available(chat, token)
                }
                404 -> PiChatRead.Unsupported
                409 -> PiChatRead.Conflict
                410 -> PiChatRead.Exited
                else -> PiChatRead.Unavailable
            }
        }
    } catch (_: IOException) {
        PiChatRead.Unavailable
    } catch (_: SerializationException) {
        PiChatRead.Unavailable
    }

    fun acknowledgePiUnread(endpoint: Endpoint, target: PaneTarget, revision: String, instanceId: String, token: String) {
        mutate {
            api.acknowledgeUnread(endpoint.workspaceUrl("ack-pi-unread"), target.request(instanceId)
                .copy(bridgeRevision = revision, token = token))
        }
    }

    fun openDraftFeed(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, instanceId: String): DraftFeed {
        val call = api.draftFeed(endpoint.workspaceUrl("stream-pi-draft"), target.request(instanceId).copy(bridgeRevision = bridgeRevision))
        return DraftFeed(call, http.json, instanceId)
    }

    class DraftFeed(private val call: Call<ResponseBody>, private val json: Json, private val instanceId: String) {
        fun close() = call.cancel()

        /** Returns true only for an unsupported route, not a transient failure. */
        fun read(accept: (PiDraftFrame) -> Unit): Boolean {
            try {
                if (call.isCanceled) return false
                val response = call.execute().discardError()
                if (response.code() == 404) return !call.isCanceled
                response.body()?.use { body ->
                    if (response.code() != 200) return false
                    val source = body.source()
                    var previous: PiDraftFrame? = null
                    while (!call.isCanceled) {
                        val size = source.indexOf('\n'.code.toByte(), 0, DraftFrameLimit + 1L)
                        if (size == -1L) return false
                        val line = source.readByteArray(size).decodeToString(throwOnInvalidSequence = true)
                        source.skip(1)
                        val frame = json.decodeFromString<DraftFrameDto>(json.checkWireJson(line, WireShape.DRAFT))
                            .toDomain(instanceId, previous)
                        previous = frame
                        if (!call.isCanceled) accept(frame)
                    }
                }
            } catch (_: IOException) {
                // No replay; the caller must open a new baseline.
            } catch (_: SerializationException) {
            }
            return false
        }
    }

    fun editLiveDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, edit: PiDraftSync.Flight): String? {
        val response = mutate {
            api.editDraft(endpoint.workspaceUrl("edit-pi-draft"), target.draftRequest(bridgeRevision, edit.basis, edit.text), "1")
        }
        return response?.takeIf { it.code() == 204 }?.headers()?.get(DraftAck)?.takeIf(DraftId::matches)
    }

    fun editPiDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, edit: PiDraftEdit): ChangeOutcome =
        when (mutate { api.editDraft(endpoint.workspaceUrl("edit-pi-draft"), target.draftRequest(bridgeRevision, edit.basis, edit.text), null) }?.code()) {
            204 -> ChangeOutcome.APPLIED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            in 400..499 -> ChangeOutcome.REJECTED
            else -> ChangeOutcome.UNCERTAIN
        }

    fun sendPiDraft(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, draft: PiSendDraft): PiSendOutcome =
        when (mutate { api.sendDraft(endpoint.workspaceUrl("send-pi-draft"), target.draftRequest(bridgeRevision, draft.basis, draft.basis.text)) }?.code()) {
            204 -> PiSendOutcome.HANDED_TO_PI
            403 -> PiSendOutcome.INPUT_DISABLED
            404 -> PiSendOutcome.UNSUPPORTED
            409 -> PiSendOutcome.REJECTED
            else -> PiSendOutcome.UNCERTAIN
        }

    fun listPiCommands(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, instanceId: String): PiCommandList = try {
        runBlocking {
            val response = api.listPiCommands(endpoint.workspaceUrl("list-pi-commands"),
                target.request(instanceId).copy(bridgeRevision = bridgeRevision)).discardError()
            if (response.code() == 200) PiCommandList.Available(response.body()?.toDomain() ?: invalidProtocol())
            else PiCommandList.Failed(commandFailure(response.code()) ?: PiCommandFailure.UNAVAILABLE)
        }
    } catch (_: IOException) {
        PiCommandList.Failed(PiCommandFailure.UNAVAILABLE)
    } catch (_: SerializationException) {
        PiCommandList.Failed(PiCommandFailure.UNAVAILABLE)
    }

    fun readPiModelSettings(target: PiWorkspaceTarget): PiModelSettingsResult =
        modelSettingsRequest(mutating = false) {
            api.piModelSettings(target.endpoint.workspaceUrl("read-pi-model-settings"), target.request())
        }

    fun setPiModelSettings(target: PiWorkspaceTarget, revision: String, choice: PiModelChoice): PiModelSettingsResult =
        modelSettingsRequest(mutating = true) {
            api.piModelSettings(target.endpoint.workspaceUrl("set-pi-model-settings"),
                target.request().copy(revision = revision, change = choice.toDto()))
        }

    private fun modelSettingsRequest(
        mutating: Boolean,
        request: suspend () -> Response<PiModelSettingsDto>,
    ): PiModelSettingsResult {
        val unavailable = if (mutating) PiModelSettingsFailure.UNCERTAIN else PiModelSettingsFailure.UNAVAILABLE
        return try {
            val response = runBlocking { request().discardError() }
            if (response.code() == 200) PiModelSettingsResult.Available(response.body()?.toDomain() ?: invalidProtocol())
            else PiModelSettingsResult.Failed(when (response.code()) {
                400 -> PiModelSettingsFailure.INVALID
                403 -> PiModelSettingsFailure.DISABLED
                404 -> PiModelSettingsFailure.UNSUPPORTED
                409 -> PiModelSettingsFailure.CONFLICT
                410 -> PiModelSettingsFailure.EXITED
                else -> unavailable
            })
        } catch (_: IOException) {
            PiModelSettingsResult.Failed(unavailable)
        } catch (_: SerializationException) {
            PiModelSettingsResult.Failed(unavailable)
        }
    }

    fun listPiHistory(target: PiWorkspaceTarget): PiHistoryRead = try {
        runBlocking {
            val response = api.listPiHistory(target.endpoint.workspaceUrl("list-pi-history"), target.request()).discardError()
            if (response.code() == 200) PiHistoryRead.Available(response.body()?.toDomain() ?: invalidProtocol())
            else PiHistoryRead.Failed(historyFailure(response.code()) ?: PiHistoryNotice.UNAVAILABLE)
        }
    } catch (_: IOException) {
        PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE)
    } catch (_: SerializationException) {
        PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE)
    }

    /** Null means admitted, not completed. A missing reply may also have been admitted. */
    fun navigatePiHistory(target: PiWorkspaceTarget, move: PiHistoryMove): PiHistoryNotice? {
        val code = mutate {
            api.navigatePiHistory(target.endpoint.workspaceUrl("navigate-pi-history"), target.request().copy(
                revision = move.revision, nodeId = move.nodeId, summarize = move.summarize, operationId = move.operationId,
            ))
        }?.code()
        return if (code == 204) null else historyFailure(code) ?: PiHistoryNotice.UNCERTAIN
    }

    fun runPiCommand(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, instanceId: String,
        attempt: PiCommandComposer.Attempt): PiCommandRun {
        if (!isValidPiDraft(attempt.arguments)) return PiCommandRun.Rejected(PiCommandFailure.INVALID)
        val code = mutate {
            api.runPiCommand(endpoint.workspaceUrl("run-pi-command"), target.request(instanceId).copy(
                bridgeRevision = bridgeRevision, commandRevision = attempt.revision,
                name = attempt.command.name, arguments = attempt.arguments,
            ))
        }?.code()
        return piCommandRunOutcome(code)
    }

    fun stopPiRun(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, run: PiStopRun): PiStopOutcome =
        when (mutate {
            api.stopPiRun(endpoint.workspaceUrl("stop-pi-run"), target.request(run.instanceId)
                .copy(bridgeRevision = bridgeRevision, stopRevision = run.revision))
        }?.code()) {
            204 -> PiStopOutcome.ACCEPTED
            400, 413, 415 -> PiStopOutcome.INVALID
            403 -> PiStopOutcome.DISABLED
            404 -> PiStopOutcome.UNSUPPORTED
            409 -> PiStopOutcome.STALE
            410 -> PiStopOutcome.EXITED
            else -> PiStopOutcome.UNCERTAIN
        }

    fun readGitChanges(target: PiWorkspaceTarget): GitChangesRead = try {
        runBlocking {
            val response = api.readGitChanges(target.endpoint.workspaceUrl("read-git-changes"), target.request()).discardError()
            if (response.code() == 200) GitChangesRead.Available(response.body()?.toDomain() ?: invalidProtocol())
            else GitChangesRead.Failed(gitChangesFailure(response.code()))
        }
    } catch (_: IOException) {
        GitChangesRead.Failed(GitChangesFailure.UNAVAILABLE)
    } catch (_: SerializationException) {
        GitChangesRead.Failed(GitChangesFailure.UNAVAILABLE)
    }

    fun commitGitChanges(target: PiWorkspaceTarget, commit: GitCommit): GitChangesFailure? {
        val code = mutate {
            api.commitGitChanges(target.endpoint.workspaceUrl("commit-git-changes"), target.request().copy(
                revision = commit.revision, paths = commit.paths, message = commit.message,
            ))
        }?.code()
        return if (code == 204) null else gitChangesFailure(code)
    }

    fun newPiSession(endpoint: Endpoint, target: PaneTarget, bridgeRevision: String, instanceId: String): PiNewSessionOutcome =
        piNewSessionOutcome(mutate {
            api.newPiSession(endpoint.workspaceUrl("new-pi-session"), target.request(instanceId).copy(bridgeRevision = bridgeRevision))
        }?.code())

    fun startAgent(endpoint: Endpoint, target: PaneTarget): ChangeOutcome =
        when (mutate { api.startAgent(endpoint.workspaceUrl("start-agent"), target.request(null)) }?.code()) {
            204 -> ChangeOutcome.APPLIED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            400, 403, 404, 405, 408, 413, 415 -> ChangeOutcome.REJECTED
            else -> ChangeOutcome.UNCERTAIN
        }

    fun listSavedChats(request: SavedChatRequest): SavedChatList = try {
        val response = runBlocking {
            api.listSavedChats(request.bridge.endpoint.workspaceUrl("list-saved-pi-sessions"), request.toDto()).discardError()
        }
        if (response.code() == 200) response.body()?.toDomain() ?: invalidProtocol()
        else SavedChatList.Failed(savedChatFailure(response.code()) ?: SavedChatFailure.UNAVAILABLE)
    } catch (_: IOException) {
        SavedChatList.Failed(SavedChatFailure.UNAVAILABLE)
    } catch (_: SerializationException) {
        SavedChatList.Failed(SavedChatFailure.UNAVAILABLE)
    }

    fun resumeSavedChat(request: SavedChatRequest, key: String, operationId: String): SavedChatOutcome =
        savedChatOutcome(request.bridge) {
            api.resumeSavedChat(request.bridge.endpoint.workspaceUrl("resume-saved-pi-session"), request.toDto(key, operationId))
        }

    fun checkSavedChat(bridge: SavedChatBridge, operationId: String): SavedChatOutcome = savedChatOutcome(bridge) {
        api.savedChatOutcome(bridge.endpoint.workspaceUrl("saved-pi-session-outcome"), SavedChatOutcomeRequest(operationId, bridge.revision))
    }

    private fun savedChatOutcome(bridge: SavedChatBridge, call: suspend () -> Response<SavedChatOutcomeDto>): SavedChatOutcome = try {
        val response = runBlocking { call().discardError() }
        if (response.code() == 200) response.body()?.toDomain(bridge) ?: invalidProtocol()
        else savedChatFailure(response.code())?.let(SavedChatOutcome::Rejected) ?: SavedChatOutcome.Uncertain
    } catch (_: IOException) {
        SavedChatOutcome.Uncertain
    } catch (_: SerializationException) {
        SavedChatOutcome.Uncertain
    }

    suspend fun listProjectFolders(endpoint: Endpoint, folderId: String): List<ProjectFolder> {
        if (!folderId.isProjectFolderId()) invalidProtocol()
        val response = api.listProjectFolders(endpoint.workspaceUrl("list-project-folders"), ProjectFoldersRequest(folderId))
            .discardError()
        if (response.code() != 200) invalidProtocol()
        return response.body()?.toDomain() ?: invalidProtocol()
    }

    fun openProject(endpoint: Endpoint, target: SessionTarget, folderId: String): ChangeOutcome {
        if (!folderId.isProjectFolderId()) return ChangeOutcome.REJECTED
        val request = OpenProjectRequest(folderId, target.id, target.generation)
        return when (mutate { api.openProject(endpoint.workspaceUrl("open-project"), request) }?.code()) {
            204 -> ChangeOutcome.APPLIED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            403 -> ChangeOutcome.REJECTED
            else -> ChangeOutcome.UNCERTAIN
        }
    }

    fun closePane(target: ClosePaneTarget): ChangeOutcome {
        if (target.impact == ClosePaneImpact.FINAL_PANE) return ChangeOutcome.LAST_PANE
        val pane = target.pane
        val request = ClosePaneRequest(
            pane.session.id, pane.session.generation, pane.windowId, pane.paneId, target.bridgeRevision,
            mode = if (target.instanceId == null) "terminal" else "pi",
            closesWindow = target.impact == ClosePaneImpact.WINDOW,
            instanceId = target.instanceId,
        )
        return when (mutate { api.closePane(target.endpoint.workspaceUrl("close-pane"), request) }?.code()) {
            204 -> ChangeOutcome.APPLIED
            400, 403 -> ChangeOutcome.REJECTED
            409 -> ChangeOutcome.TARGET_UNAVAILABLE
            422 -> ChangeOutcome.LAST_PANE
            else -> ChangeOutcome.UNCERTAIN
        }
    }

    private fun mutate(request: suspend () -> Response<Unit>): Response<Unit>? = try {
        runBlocking { request().discardError() }
    } catch (_: IOException) {
        null
    }
}

private fun Endpoint.workspaceUrl(action: String) = url("v1/workspace/$action")
private fun Endpoint.url(path: String): HttpUrl = HttpUrl.Builder()
    .scheme("http").host(host).port(port).addPathSegments(path).build()

private fun PiWorkspaceTarget.request() = pane.request(instanceId).copy(bridgeRevision = bridgeRevision)

private fun gitChangesFailure(code: Int?): GitChangesFailure = when (code) {
    404 -> GitChangesFailure.UNSUPPORTED
    409 -> GitChangesFailure.STALE
    400, 403, 415, 422 -> GitChangesFailure.REJECTED
    413 -> GitChangesFailure.TOO_LARGE
    else -> GitChangesFailure.UNAVAILABLE
}

private fun PaneTarget.request(instanceId: String?) = PaneRequest(session.id, session.generation, windowId, paneId, instanceId)

private fun PaneTarget.draftRequest(bridgeRevision: String, basis: PiDraftBasis, text: String) =
    request(basis.instanceId).copy(bridgeRevision = bridgeRevision, draftRevision = basis.revision, text = text)

private fun <T> Response<T>.discardError(): Response<T> = apply { errorBody()?.close() }

internal fun piCommandRunOutcome(code: Int?): PiCommandRun = when (code) {
    204 -> PiCommandRun.HandedToPi
    else -> commandFailure(code)?.let(PiCommandRun::Rejected) ?: PiCommandRun.Uncertain
}

internal fun piNewSessionOutcome(code: Int?): PiNewSessionOutcome = when (code) {
    204 -> PiNewSessionOutcome.ACCEPTED
    400, 413, 415 -> PiNewSessionOutcome.INVALID
    403 -> PiNewSessionOutcome.DISABLED
    404 -> PiNewSessionOutcome.UNSUPPORTED
    409 -> PiNewSessionOutcome.BLOCKED
    410 -> PiNewSessionOutcome.EXITED
    else -> PiNewSessionOutcome.UNCERTAIN
}

private fun commandFailure(code: Int?): PiCommandFailure? = when (code) {
    400, 413, 415 -> PiCommandFailure.INVALID
    403 -> PiCommandFailure.DISABLED
    404 -> PiCommandFailure.UNSUPPORTED
    409 -> PiCommandFailure.STALE
    410 -> PiCommandFailure.EXITED
    else -> null
}

private fun historyFailure(code: Int?) = when (code) {
    400, 413, 415 -> PiHistoryNotice.INVALID
    403 -> PiHistoryNotice.DISABLED
    404 -> PiHistoryNotice.UNSUPPORTED
    409 -> PiHistoryNotice.CONFLICT
    410 -> PiHistoryNotice.EXITED
    else -> null
}

private fun savedChatFailure(code: Int): SavedChatFailure? = when (code) {
    400 -> SavedChatFailure.INVALID
    403 -> SavedChatFailure.DISABLED
    404 -> SavedChatFailure.UNSUPPORTED
    409 -> SavedChatFailure.CONFLICT
    410 -> SavedChatFailure.GONE
    else -> null
}
