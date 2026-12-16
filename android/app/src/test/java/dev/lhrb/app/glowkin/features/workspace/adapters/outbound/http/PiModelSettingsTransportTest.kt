package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PiModelSettingsTransportTest {
    private val target = PiWorkspaceTarget(Endpoint.parse("bridge.test", 8080),
        PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3"), "bridge", "pi")
    private val targetFields = mapOf("sessionId" to "\$1", "generation" to "generation", "windowId" to "@2", "paneId" to "%3",
        "bridgeRevision" to "bridge", "instanceId" to "pi").mapValues { JsonPrimitive(it.value) }
    private val revision = "a".repeat(32)
    private val first = """{"provider":"p1","id":"shared","name":"Model"}"""
    private val second = """{"provider":"p2","id":"shared","name":"Model"}"""
    private val outsideCatalog = """{"provider":"p3","id":"other","name":""}"""
    private val settings = """{"revision":"$revision","models":[$second,$first],"model":$outsideCatalog,"effort":"low","efforts":["off","low"]}"""
    private val unavailable = PiModelSettingsResult.Failed(PiModelSettingsFailure.UNAVAILABLE)
    private val uncertain = PiModelSettingsResult.Failed(PiModelSettingsFailure.UNCERTAIN)

    @Test fun readsBoundTargetAndKeepsOrderedCatalogAndUnlistedCurrentModel() {
        val result = read(settings) as PiModelSettingsResult.Available
        assertEquals(PiModelSettings(revision, listOf(PiModel("p2", "shared", "Model"), PiModel("p1", "shared", "Model")),
            PiModel("p3", "other", ""), "low", listOf("off", "low")), result.settings)
        val withoutModel = read(settings.replace(outsideCatalog, "null").replace("[\"off\",\"low\"]", "[]"))
            as PiModelSettingsResult.Available
        assertNull(withoutModel.settings.model)
        assertTrue(withoutModel.settings.efforts.isEmpty())
    }

    @Test fun postsOnlyExactChoiceAndReturnsConfirmedSettings() {
        val cases = listOf(
            PiModelChoice.Model("p1", "shared") to """{"kind":"model","provider":"p1","id":"shared"}""",
            PiModelChoice.Effort("low") to """{"kind":"effort","effort":"low"}""",
        )
        for ((choice, change) in cases) {
            val result = transport { req ->
                assertRequest(req, "set-pi-model-settings", mapOf(
                    "revision" to JsonPrimitive(revision), "change" to Json.parseToJsonElement(change),
                ))
                response(req, 200, settings)
            }.setPiModelSettings(target, revision, choice)
            assertEquals(read(settings), result)
        }
    }

    @Test fun mapsRejectionAndUncertaintyAndDoesNotReplayAWrite() {
        for ((status, failure) in mapOf(400 to PiModelSettingsFailure.INVALID, 403 to PiModelSettingsFailure.DISABLED,
            404 to PiModelSettingsFailure.UNSUPPORTED, 409 to PiModelSettingsFailure.CONFLICT,
            410 to PiModelSettingsFailure.EXITED, 503 to PiModelSettingsFailure.UNAVAILABLE)) {
            val expected = PiModelSettingsResult.Failed(failure)
            assertEquals(expected, read("", status))
            assertEquals(if (status == 503) uncertain else expected, set(status))
        }
        assertEquals(uncertain, set(null))
        assertEquals(uncertain, set(200)) // A malformed success reply does not prove rejection.
    }

    @Test fun rejectsMalformedSettingsAndEnforcesByteLimits() {
        for (invalid in listOf(
            settings.replace(revision, revision.uppercase()), settings.replace("\"model\":$outsideCatalog,", ""),
            settings.replace(outsideCatalog, "null"), settings.replace("\"shared\"", "\"\""),
            settings.replace("\"p1\"", "\"${"é".repeat(129)}\""), settings.replace("Model", "é".repeat(257)),
            settings.replace("\"provider\":\"p1\"", "\"provider\":\"p1\",\"provider\":\"p2\""),
            settings.replace("\"effort\":\"low\"", "\"effort\":\"low\",\"effort\":\"off\""),
            settings.padEnd(256 * 1024 + 1),
        )) assertEquals(unavailable, read(invalid))
    }

    private fun read(body: String, status: Int = 200) = transport { req ->
        assertRequest(req, "read-pi-model-settings")
        assertEquals("no-cache, no-store", req.header("Cache-Control"))
        response(req, status, body)
    }.readPiModelSettings(target)

    private fun set(status: Int?): PiModelSettingsResult {
        var calls = 0
        val result = transport { req ->
            calls++
            if (status == null) throw IOException("no response")
            response(req, status, "")
        }.setPiModelSettings(target, revision, PiModelChoice.Effort("low"))
        assertEquals(1, calls)
        return result
    }

    private fun assertRequest(request: Request, route: String, extraFields: Map<String, JsonElement> = emptyMap()) {
        assertEquals("POST", request.method)
        assertEquals("http://bridge.test:8080/v1/workspace/$route", request.url.toString())
        val body = checkNotNull(request.body)
        assertTrue(body.isOneShot())
        assertEquals("application/json", body.contentType().toString())
        assertEquals(JsonObject(targetFields + extraFields),
            Json.parseToJsonElement(Buffer().also(body::writeTo).readUtf8()))
    }

    private fun transport(exchange: (Request) -> Response) = HttpSnapshotTransport(
        BridgeHttp(exchange = Interceptor { exchange(it.request()) }),
    )

    private fun response(request: Request, status: Int, body: String) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(status).message("reply")
        .header("Content-Type", "application/json").body(body.toResponseBody()).build()
}
