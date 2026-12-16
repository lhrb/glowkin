package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PiHistoryTransportTest {
    private val target = PiWorkspaceTarget(Endpoint.parse("bridge.test", 8080),
        PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3"), "bridge", "pi")
    private val targetFields = mapOf("sessionId" to "\$1", "generation" to "generation", "windowId" to "@2", "paneId" to "%3",
        "bridgeRevision" to "bridge", "instanceId" to "pi").mapValues { JsonPrimitive(it.value) }
    private val revision = "a".repeat(32)
    private val id = "b".repeat(32)
    private val root = """{"id":"root_1","parentId":null,"label":"Root"}"""
    private val branch = """{"id":"branch-2","parentId":"root_1","label":"Branch"}"""

    @Test fun listsOnlyTheBoundTargetAndDecodesTreeAndOptionalNavigation() {
        val base = read(tree("$root,$branch", current = "\"root_1\"")) as PiHistoryRead.Available
        assertEquals(PiHistorySnapshot(revision, "root_1", listOf(
            PiHistoryNode("root_1", null, "Root"), PiHistoryNode("branch-2", "root_1", "Branch"),
        ), null), base.snapshot)
        for (state in PiHistoryNavigationState.entries) {
            val result = read(tree(navigation = """, "navigation":{"id":"$id","state":"${state.name.lowercase()}"}"""))
                as PiHistoryRead.Available
            assertEquals(PiHistoryNavigation(id, state), result.snapshot.navigation)
            assertNull(result.snapshot.currentId)
        }
    }

    @Test fun rejectsMalformedOrUnboundedGraphsAndOperationReceipts() {
        val tooMany = (1..513).joinToString(",") { """{"id":"$it","parentId":null,"label":"Entry"}""" }
        val malformed = listOf(
            tree("$branch,$root"), tree("$root,$root"), tree(tooMany), tree(root, current = "\"absent\""),
            tree(root.replace("root_1", "root.1")), tree(root.replace("root_1", "x".repeat(65))),
            tree(root.replace("Root", "")), tree(root.replace("Root", "a".repeat(257))),
            tree(root.replace("Root", "é".repeat(129))), tree(root.replace("Root", "\\u200e")),
            tree(root.replace("Root", "\\udb40\\udc01")), tree(root.replace("Root", "line\\nbreak")),
            tree(root.replace("\"parentId\":null,", "")), tree().replace("\"currentId\":null,", ""),
            tree().replace(revision, revision.uppercase()), tree(navigation = ""","navigation":null"""),
            tree(navigation = ""","navigation":{"id":"bad","state":"pending"}"""),
            tree(navigation = ""","navigation":{"id":"$id","state":"done"}"""),
            tree(navigation = ""","navigation":{"id":"$id","state":"pending","state":"succeeded"}"""),
        )
        for (json in malformed) assertEquals(PiHistoryRead.Failed(PiHistoryNotice.UNAVAILABLE), read(json))
        for ((status, notice) in mapOf(403 to PiHistoryNotice.DISABLED, 404 to PiHistoryNotice.UNSUPPORTED,
            409 to PiHistoryNotice.CONFLICT, 410 to PiHistoryNotice.EXITED, 503 to PiHistoryNotice.UNAVAILABLE)) {
            assertEquals(PiHistoryRead.Failed(notice), read("", status))
        }
    }

    @Test fun postsOneShotNavigationEvenWhenDeliveryIsUncertain() {
        val cases = mapOf(204 to null, 403 to PiHistoryNotice.DISABLED, 404 to PiHistoryNotice.UNSUPPORTED,
            409 to PiHistoryNotice.CONFLICT, 410 to PiHistoryNotice.EXITED, 503 to PiHistoryNotice.UNCERTAIN,
            null to PiHistoryNotice.UNCERTAIN)
        for ((code, expected) in cases) {
            var calls = 0
            val transport = transport { request ->
                calls++
                val fields = targetFields + mapOf("revision" to JsonPrimitive(revision), "operationId" to JsonPrimitive(id),
                    "nodeId" to JsonPrimitive("branch-2"), "summarize" to JsonPrimitive(false))
                assertRequest(request, "navigate-pi-history", JsonObject(fields))
                if (code == null) throw IOException("no response")
                response(request, code, "")
            }
            assertEquals(expected, transport.navigatePiHistory(target, PiHistoryMove(revision, "branch-2", false, id)))
            assertEquals(1, calls)
        }
    }

    private fun tree(nodes: String = "", current: String = "null", navigation: String = "") =
        """{"revision":"$revision","currentId":$current,"nodes":[$nodes]$navigation}"""

    private fun read(body: String, code: Int = 200) = transport { request ->
        assertRequest(request, "list-pi-history", JsonObject(targetFields))
        assertEquals("no-cache, no-store", request.header("Cache-Control"))
        response(request, code, body)
    }.listPiHistory(target)

    private fun assertRequest(request: Request, route: String, fields: JsonObject) {
        assertEquals("POST", request.method)
        assertEquals("http://bridge.test:8080/v1/workspace/$route", request.url.toString())
        val body = checkNotNull(request.body)
        assertTrue(body.isOneShot())
        assertEquals("application/json", body.contentType().toString())
        assertEquals(fields, Json.parseToJsonElement(Buffer().also(body::writeTo).readUtf8()).jsonObject)
    }

    private fun transport(exchange: (Request) -> Response) = HttpSnapshotTransport(
        BridgeHttp(exchange = Interceptor { exchange(it.request()) }),
    )

    private fun response(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("reply")
        .header("Content-Type", "application/json").body(body.toResponseBody()).build()
}
