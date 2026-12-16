package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.*
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PiActivityTransportTest {
    private val endpoint = Endpoint.parse("bridge.test", 8080)
    private val target = PaneTarget(SessionTarget("\$1", "generation"), "@2", "%3")

    @Test fun optsInAndDistinguishesUnavailableAndEmptySubagents() {
        val legacy = (read() as PiChatRead.Available).snapshot
        assertNull(legacy.work)
        assertEquals(listOf("legacy"), legacy.subagents)
        val unavailable = (read(work = """{"promptTitle":"Choose a profile"}""") as PiChatRead.Available).snapshot
        assertEquals(PiChatWork(null, "Choose a profile", null), unavailable.work)
        val empty = (read(work = """{"subagents":[]}""") as PiChatRead.Available).snapshot
        assertEquals(PiChatWork(null, null, emptyList()), empty.work)
    }

    @Test fun mapsBoundedWorkAndInlineOrStandaloneOutcomes() {
        val task = "😀".repeat(80) // 160 UTF-16 code units.
        val work = """{"tool":{"name":"read","target":"report.toml"},"subagents":[
            ${row("queued", state = "queued")},
            ${row("running", extra = """, "task":"$task", "toolUses":1000000""")},
            ${row("completed", state = "completed", extra = """, "toolUses":0""")},
            ${row("failed", state = "failed")},
            ${row("stopped", state = "stopped")}
        ]}"""
        val messages = """[
            {"id":"a","role":"assistant","text":"","outcome":"limit"},
            {"id":"b","role":"assistant","text":"Partial reply","outcome":"truncated"},
            {"id":"c","role":"assistant","text":"","outcome":"aborted"},
            {"id":"d","role":"assistant","text":"","outcome":"error"}
        ]"""
        val snapshot = (read(work, messages) as PiChatRead.Available).snapshot
        assertEquals(
            PiChatWork(PiCurrentTool("read", "report.toml"), null, listOf(
                PiSubagent("queued", "builder", null, PiSubagentState.QUEUED, null),
                PiSubagent("running", "builder", task, PiSubagentState.RUNNING, 1_000_000),
                PiSubagent("completed", "builder", null, PiSubagentState.COMPLETED, 0),
                PiSubagent("failed", "builder", null, PiSubagentState.FAILED, null),
                PiSubagent("stopped", "builder", null, PiSubagentState.STOPPED, null),
            )),
            snapshot.work,
        )
        assertEquals(listOf("", "Partial reply", "", ""), snapshot.messages.map { it.text })
        assertEquals(listOf(PiAssistantOutcome.LIMIT, PiAssistantOutcome.TRUNCATED,
            PiAssistantOutcome.ABORTED, PiAssistantOutcome.ERROR), snapshot.messages.map { it.outcome })
    }

    @Test fun mapsSubagentStopReasonsTurnProgressAndWaiting() {
        val work = """{"subagents":[
            ${row("running", extra = ""","turnsUsed":1000000,"turnLimit":1000000,"waitingForAnswer":false""")},
            ${row("waiting", "completed", ""","turnsUsed":0,"waitingForAnswer":true""")},
            ${row("limit", "stopped", ""","stopReason":"turnLimit","turnsUsed":1,"turnLimit":1,"toolUses":2""")},
            ${row("cancel", "stopped", ""","stopReason":"cancelled"""")},
            ${row("failure", "failed", ""","stopReason":"failed"""")}
        ]}"""
        val snapshot = (read(work) as PiChatRead.Available).snapshot
        assertEquals(listOf(
            PiSubagent("running", "builder", null, PiSubagentState.RUNNING, null,
                turnsUsed = 1_000_000, turnLimit = 1_000_000),
            PiSubagent("waiting", "builder", null, PiSubagentState.COMPLETED, null,
                turnsUsed = 0, waitingForAnswer = true),
            PiSubagent("limit", "builder", null, PiSubagentState.STOPPED, 2,
                stopReason = PiSubagentStopReason.TURN_LIMIT, turnsUsed = 1, turnLimit = 1),
            PiSubagent("cancel", "builder", null, PiSubagentState.STOPPED, null,
                stopReason = PiSubagentStopReason.CANCELLED),
            PiSubagent("failure", "builder", null, PiSubagentState.FAILED, null,
                stopReason = PiSubagentStopReason.FAILED),
        ), snapshot.work?.subagents)
    }

    @Test fun rejectsInvalidSubagentActivityFields() {
        val invalid = listOf(
            row("1", "stopped", ""","stopReason":null"""),
            row("1", "stopped", ""","stopReason":"unknown""""),
            row("1", "stopped", ""","stopReason":"failed""""),
            row("1", "failed", ""","stopReason":"turnLimit""""),
            row("1", "completed", ""","stopReason":"cancelled""""),
            row("1", "queued", ""","turnsUsed":0,"turnLimit":1"""),
            row("1", extra = ""","turnLimit":1"""),
            row("1", extra = ""","turnsUsed":2,"turnLimit":1"""),
            row("1", extra = ""","turnsUsed":0,"turnLimit":0"""),
            row("1", extra = ""","waitingForAnswer":true"""),
            row("1", "completed", ""","waitingForAnswer":null"""),
            row("1", "completed", ""","waitingForAnswer":"true""""),
            row("1", "completed", ""","waitingForAnswer":1"""),
        ) + listOf("null", "-1", "1000001", "1.5", "1e0", "\"1\"").flatMap { value ->
            listOf(
                row("1", extra = ""","turnsUsed":$value"""),
                row("1", extra = ""","turnsUsed":0,"turnLimit":$value"""),
            )
        }
        for (row in invalid) assertEquals(row, PiChatRead.Unavailable, read("""{"subagents":[$row]}"""))
    }

    @Test fun rejectsMalformedWorkWithoutExposingIt() {
        val longTask = "😀".repeat(80) + "x"
        val invalid = listOf(
            "null", """{"subagents":null}""", """{"tool":null}""", """{"promptTitle":null}""",
            """{"tool":{"name":"read","target":null}}""", """{"tool":{"name":123}}""",
            """{"tool":{"name":"bash","target":"secret.txt"}}""",
            """{"tool":{"name":"edit","target":"folder/report.txt"}}""",
            """{"tool":{"name":"write","target":"folder\\report.txt"}}""",
            """{"tool":{"name":"write","target":"C:report.txt"}}""",
            """{"tool":{"name":"read","target":".."}}""",
            """{"tool":{"name":"read","name":"write"}}""",
            """{"promptTitle":"a","promptTitle":"b"}""",
            """{"promptTitle":"${"x".repeat(129)}"}""",
            """{"subagents":[${row("same")},${row("same")}]}""",
            """{"subagents":[${row("1", state = "failed")},${row("2")}]}""",
            """{"subagents":[${(1..13).joinToString(",") { row(it.toString()) }}]}""",
            """{"subagents":[${row("x".repeat(129))}]}""",
            """{"subagents":[${row("1", extra = ",\"task\":\"$longTask\"")}]}""",
        ) + listOf("\\u0000", "\\u202e", "\\ud800", "\\u2028", "\\u2029", "\\udb40\\udc01").map {
            """{"promptTitle":"Unsafe$it"}"""
        } + listOf("null", "-1", "1000001", "1.5", "1e0", "\"1\"").map {
            """{"subagents":[${row("1", extra = ""","toolUses":$it""")}]}"""
        } + """{"subagents":[${row("1", extra = ""","task":null""")}]}"""
        for (work in invalid) assertEquals(work, PiChatRead.Unavailable, read(work))
    }

    @Test fun rejectsInvalidOutcomes() {
        for ((role, value) in listOf(
            "user" to "\"limit\"", "tool" to "\"error\"", "assistant" to "null",
            "assistant" to "\"provider error details\"", "assistant" to "\"limit\",\"outcome\":\"error\"",
        )) {
            assertEquals(PiChatRead.Unavailable,
                read(messages = """[{"id":"a","role":"$role","text":"reply","outcome":$value}]"""))
        }
    }

    private fun row(id: String, state: String = "running", extra: String = "") =
        """{"id":"$id","type":"builder","state":"$state"$extra}"""

    private fun read(work: String? = null, messages: String = "[]"): PiChatRead {
        val optionalWork = work?.let { ""","work":$it""" }.orEmpty()
        val body = """{"instanceId":"pi","draftRevision":"draft","draft":"pc","messages":$messages,
            "subagents":["legacy"],"activity":"working","queued":false,"inputEnabled":true$optionalWork}"""
        val transport = HttpSnapshotTransport(BridgeHttp(exchange = Interceptor { chain ->
            val request = chain.request()
            assertEquals("/v1/workspace/read-pi-chat", request.url.encodedPath)
            assertEquals("1", request.header("X-Glowkin-Chat-Activity"))
            assertEquals("1", request.header("X-Glowkin-Chat-Details"))
            assertEquals("1", request.header("X-Glowkin-Pi-Stop"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("reply")
                .header("Content-Type", "application/json").body(body.toResponseBody()).build()
        }))
        return transport.readPiChat(endpoint, target, "pi")
    }
}
