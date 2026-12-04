package dev.lhrb.app.glowkin.features.connection.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class PiCommandsWireTest {
    private val revision = "0123456789abcdef0123456789abcdef"

    @Test fun runPayloadHasOnlyTheFlatRouteAndCommandFieldsIncludingEmptyArguments() {
        val request = PaneRequest("session", "generation", "window", "pane", "instance", "bridge",
            commandRevision = revision, name = "skill:plan-feature", arguments = "")
        val fields = Json.parseToJsonElement(Json.encodeToString(request)).jsonObject
        assertEquals(mapOf("sessionId" to "session", "generation" to "generation", "windowId" to "window",
            "paneId" to "pane", "instanceId" to "instance", "bridgeRevision" to "bridge", "commandRevision" to revision,
            "name" to "skill:plan-feature", "arguments" to ""), fields.mapValues { it.value.jsonPrimitive.content })
    }

    @Test fun catalogAcceptsOnlyBoundedUnambiguousPromptAndSkillMetadata() {
        fun decode(items: String, token: String = revision): PiCommandCatalog {
            val raw = """{"commandRevision":"$token","commands":[$items]}"""
            return Json.decodeFromString<PiCommandCatalogDto>(Json.checkWireJson(raw, WireShape.COMMANDS)).toDomain()
        }
        val prompt = """{"name":"daily","kind":"prompt","description":""}"""
        val skill = """{"name":"skill:plan-feature","kind":"skill","description":"Plan a feature"}"""
        assertEquals(emptyList<PiCommand>(), decode("").commands)
        assertEquals(listOf(PiCommand("daily", PiCommandKind.PROMPT, ""),
            PiCommand("skill:plan-feature", PiCommandKind.SKILL, "Plan a feature")), decode("$prompt,$skill").commands)
        for (invalid in listOf("$prompt,$prompt", prompt.replace("daily", "/daily"), prompt.replace("daily", "new"),
            prompt.replace("prompt", "extension"), skill.replace("Plan a feature", "Line\\nBreak"),
            skill.replace("Plan a feature", "é".repeat(257)), prompt.replace("\"kind\"", "\"name\":\"other\",\"kind\""),
            (1..129).joinToString(",") { prompt.replace("daily", "daily$it") })) {
            assertThrows(WireProtocolException::class.java) { decode(invalid) }
        }
        assertThrows(WireProtocolException::class.java) { decode(prompt, revision.uppercase()) }
    }

    @Test fun onlyAcknowledgedAndDefinitiveRejectionsAvoidTheUncertaintyPath() {
        assertEquals(PiCommandRun.HandedToPi, piCommandRunOutcome(204))
        for ((code, failure) in mapOf(400 to PiCommandFailure.INVALID, 403 to PiCommandFailure.DISABLED,
            404 to PiCommandFailure.UNSUPPORTED, 409 to PiCommandFailure.STALE, 410 to PiCommandFailure.EXITED)) {
            assertEquals(PiCommandRun.Rejected(failure), piCommandRunOutcome(code))
        }
        for (code in listOf(null, 503, 502, 500, 200)) assertEquals(PiCommandRun.Uncertain, piCommandRunOutcome(code))
    }
}
