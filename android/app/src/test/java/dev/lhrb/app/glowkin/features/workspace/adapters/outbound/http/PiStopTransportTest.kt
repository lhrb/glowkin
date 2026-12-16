package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PiStopTransportTest {
    private val endpoint = Endpoint.parse("bridge.test", 8080)
    private val target = PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3")
    private val revision = "0123456789abcdef0123456789abcdef"

    @Test fun chatOptsIntoStopAndRetainsCompatibilityWithOmittedTokens() {
        fun read(stopField: String): PiChatRead = transport { request ->
            assertEquals("/v1/workspace/read-pi-chat", request.url.encodedPath)
            assertEquals("1", request.header("X-Glowkin-Pi-Stop"))
            assertEquals("1", request.header("X-Glowkin-Chat-Details"))
            assertEquals("1", request.header("X-Glowkin-Pi-Unread"))
            response(request, 200, """{"instanceId":"pi","draftRevision":"draft","draft":"pc","messages":[],"subagents":null,"activity":"working","queued":true,"inputEnabled":true$stopField}""")
        }.readPiChat(endpoint, target, "pi", opening = true)

        val legacy = (read("") as PiChatRead.Available).snapshot
        assertNull(legacy.stopRevision)
        assertEquals("pc", legacy.draft)
        val current = (read(",\"stopRevision\":\"$revision\"") as PiChatRead.Available).snapshot
        assertEquals(legacy.copy(stopRevision = revision), current)
        for (invalid in listOf("null", "123", "\"short\"", "\"${revision.uppercase()}\"", "\"$revision\",\"stopRevision\":\"$revision\"")) {
            assertEquals(PiChatRead.Unavailable, read(",\"stopRevision\":$invalid"))
        }
    }

    @Test fun stopPostsOnlyTheBoundTargetAndRunOnceAndClassifiesTheResponse() {
        val statuses = mapOf(204 to PiStopOutcome.ACCEPTED, 400 to PiStopOutcome.INVALID, 403 to PiStopOutcome.DISABLED,
            404 to PiStopOutcome.UNSUPPORTED, 409 to PiStopOutcome.STALE, 410 to PiStopOutcome.EXITED,
            503 to PiStopOutcome.UNCERTAIN, 200 to PiStopOutcome.UNCERTAIN, null to PiStopOutcome.UNCERTAIN)
        for ((status, expected) in statuses) {
            var calls = 0
            val transport = transport { request ->
                calls++
                assertEquals("POST", request.method)
                assertEquals("http://bridge.test:8080/v1/workspace/stop-pi-run", request.url.toString())
                val body = checkNotNull(request.body)
                assertEquals("application/json", body.contentType().toString())
                assertTrue(body.isOneShot())
                val encoded = Buffer().also(body::writeTo).readUtf8()
                val fields = Json.parseToJsonElement(encoded).jsonObject
                assertTrue(fields.values.all { it.jsonPrimitive.isString })
                assertEquals(mapOf("sessionId" to "\$1", "generation" to "generation", "windowId" to "@2", "paneId" to "%3",
                    "instanceId" to "pi", "bridgeRevision" to "bridge", "stopRevision" to revision),
                    fields.mapValues { it.value.jsonPrimitive.content })
                if (status == null) throw IOException("no response")
                response(request, status)
            }
            assertEquals(expected, transport.stopPiRun(endpoint, target, "bridge", PiStopRun("pi", revision)))
            assertEquals(1, calls)
        }
    }

    private fun transport(exchange: (Request) -> Response) = HttpSnapshotTransport(
        BridgeHttp(exchange = Interceptor { exchange(it.request()) }),
    )

    private fun response(request: Request, status: Int, body: String = "") = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("reply")
        .header("Content-Type", "application/json").body(body.toResponseBody()).build()
}
