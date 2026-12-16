package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.resumechat.domain.*
import dev.lhrb.app.glowkin.features.workspace.domain.*
import java.io.IOException
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SavedChatTransportTest {
    private val endpoint = Endpoint.parse("bridge.test", 8080)
    private val bridge = SavedChatBridge(endpoint, "bridge")
    private val instance = "a".repeat(32)
    private val operation = "b".repeat(32)
    private val pane = PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3")
    private val source = PiWorkspaceTarget(endpoint, pane, bridge.revision, instance)
    private val sourceJson = """{"sessionId":"${pane.session.id}","generation":"generation","windowId":"@2","paneId":"%3","instanceId":"$instance","bridgeRevision":"bridge"}"""

    @Test fun `capability defaults off and attachment needs current inventory but not close-pane permission`() {
        fun fetch(suffix: String) = transport("/v1/connection/snapshot", reply = """{"protocolVersion":1,"revision":"bridge"$suffix}""").fetch(endpoint)
        assertFalse(fetch("").resumeSavedChat)
        val snapshot = fetch(""", "resumeSavedChat":true""")
        assertTrue(snapshot.resumeSavedChat)
        val row = WorkspacePane("@2", null, "%3", mode = PaneMode.PI)
        val current = WorkspaceState(endpoint, ConnectionStatus.CONNECTED, snapshot.copy(workspace = Workspace.Ready(pane.session, "work", listOf(row))))
        assertTrue(bridge.canAttach(source, current))
        assertFalse(bridge.canAttach(source, current.copy(stale = true)))
        assertFalse(bridge.canAttach(source.copy(pane = pane.copy(session = pane.session.copy(generation = "new"))), current))
        assertFalse(bridge.canAttach(source, current.copy(snapshot = snapshot.copy(workspace = Workspace.Ready(pane.session, "work",
            listOf(row.copy(piInstanceId = "c".repeat(32))))))))
    }

    @Test fun `lists both scopes with the revision and only includes the exact folder source for this folder`() {
        val row = """{"key":"opaque/+key","name":null,"preview":"Write tests","cwd":"/pc/project","lastActivity":"2026-03-12T10:24:00+01:00","liveStatus":"open"}"""
        val expected = SavedChat("opaque/+key", null, "Write tests", "/pc/project", Instant.parse("2026-03-12T09:24:00Z"), true)
        val all = transport("/v1/workspace/list-saved-pi-sessions", """{"scope":"allProjects","bridgeRevision":"bridge"}""",
            """{"sessions":[$row]}""")
        assertEquals(SavedChatList.Available(listOf(expected), null), all.listSavedChats(SavedChatRequest(bridge)))
        val scoped = transport("/v1/workspace/list-saved-pi-sessions", """{"scope":"thisFolder","bridgeRevision":"bridge","source":$sourceJson}""",
            """{"sessions":[${row.replace("\"open\"", "\"unknown\"")}],"folder":"/pc/project"}""")
        assertEquals(SavedChatList.Available(listOf(expected.copy(alreadyOpen = false)), "/pc/project"),
            scoped.listSavedChats(SavedChatRequest(bridge, source)))
    }

    @Test fun `resume is one shot and outcome has no source or saved row key`() {
        val resumePath = "/v1/workspace/resume-saved-pi-session"
        val resumeBody = """{"scope":"thisFolder","bridgeRevision":"bridge","source":$sourceJson,"key":"opaque/+key","operationId":"$operation"}"""
        val request = SavedChatRequest(bridge, source)
        assertEquals(SavedChatOutcome.Pending, transport(resumePath, resumeBody, """{"state":"pending"}""")
            .resumeSavedChat(request, "opaque/+key", operation))
        assertEquals(SavedChatOutcome.Uncertain, transport(resumePath, resumeBody).resumeSavedChat(request, "opaque/+key", operation))
        val path = "/v1/workspace/saved-pi-session-outcome"
        val body = """{"operationId":"$operation","bridgeRevision":"bridge"}"""
        assertEquals(SavedChatOutcome.Verified(source), transport(path, body, """{"state":"verified","target":$sourceJson}""")
            .checkSavedChat(bridge, operation))
        assertEquals(SavedChatOutcome.Uncertain, transport(path, body, """{"state":"verified","target":${sourceJson.replace("\"bridge\"", "\"old\"")}}""")
            .checkSavedChat(bridge, operation))
        assertEquals(SavedChatOutcome.Uncertain, transport(path, body, """{"state":"verified"}""").checkSavedChat(bridge, operation))
    }

    @Test fun `maps missing folders and distinguishes rejected mutations from transport uncertainty`() {
        val list = "/v1/workspace/list-saved-pi-sessions"
        val resume = "/v1/workspace/resume-saved-pi-session"
        val request = SavedChatRequest(bridge)
        val listBody = """{"scope":"allProjects","bridgeRevision":"bridge"}"""
        val resumeBody = """{"scope":"allProjects","bridgeRevision":"bridge","key":"chat","operationId":"$operation"}"""
        for ((status, failure) in mapOf(400 to SavedChatFailure.INVALID, 403 to SavedChatFailure.DISABLED,
            404 to SavedChatFailure.UNSUPPORTED, 409 to SavedChatFailure.CONFLICT, 410 to SavedChatFailure.GONE)) {
            assertEquals(SavedChatList.Failed(failure), transport(list, listBody, "", status).listSavedChats(request))
            assertEquals(SavedChatOutcome.Rejected(failure), transport(resume, resumeBody, "", status).resumeSavedChat(request, "chat", operation))
        }
        assertEquals(SavedChatList.Failed(SavedChatFailure.UNAVAILABLE), transport(list, listBody, "", 503).listSavedChats(request))
        assertEquals(SavedChatOutcome.Uncertain, transport(resume, resumeBody, "", 503).resumeSavedChat(request, "chat", operation))
    }

    private fun transport(path: String, requestBody: String? = null, reply: String? = null, status: Int = 200): HttpSnapshotTransport {
        var calls = 0
        return HttpSnapshotTransport(BridgeHttp(exchange = Interceptor { chain ->
            assertEquals(1, ++calls)
            val request = chain.request()
            assertEquals(path, request.url.encodedPath)
            if (requestBody != null) {
                assertEquals("POST", request.method)
                assertEquals(15_000, chain.readTimeoutMillis())
                val body = checkNotNull(request.body)
                assertTrue(body.isOneShot())
                val encoded = Buffer().also(body::writeTo).readUtf8()
                assertEquals(Json.parseToJsonElement(requestBody).jsonObject, Json.parseToJsonElement(encoded).jsonObject)
            } else assertEquals(3000, chain.readTimeoutMillis())
            if (reply == null) throw IOException("connection lost after dispatch")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("reply")
                .header("Content-Type", "application/json").body(reply.toResponseBody()).build()
        }))
    }
}
