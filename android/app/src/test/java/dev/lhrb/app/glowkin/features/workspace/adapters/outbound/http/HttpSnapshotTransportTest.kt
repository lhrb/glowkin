package dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionFailure
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.workspace.domain.*
import dev.lhrb.app.glowkin.features.openproject.domain.ProjectFolder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpSnapshotTransportTest {
    @Test fun httpAdapterFetchesAnonymousAuthoritativeSnapshotsWithoutCaching() {
        val requests = mutableListOf<String>()
        serve(listOf(200 to "\uFEFF" + """{"protocolVersion":1,"revision":"one"}""",
                     200 to """{"protocolVersion":1,"revision":"after-restart","futureField":true}"""), requests) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            assertEquals(Snapshot("one"), transport.fetch(endpoint))
            assertEquals(Snapshot("after-restart"), transport.fetch(endpoint))
        }
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals("GET /v1/connection/snapshot HTTP/1.1", request.lineSequence().first())
            assertFalse(request.contains("Authorization:", ignoreCase = true))
            assertFalse(request.contains("Cookie:", ignoreCase = true))
        }
    }

    @Test fun legacyPaneInputCapabilityDoesNotChangeTheChatInventory() {
        val responses = listOf("", ",\"paneInputEnabled\":false", ",\"paneInputEnabled\":true")
            .map { 200 to """{"protocolVersion":1,"revision":"r"$it}""" }
        serve(responses) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            repeat(responses.size) { assertEquals(Snapshot("r"), transport.fetch(endpoint)) }
        }
    }

    @Test fun snapshotReadsStartAgentCapabilityAndDefaultsToFalse() {
        val responses = listOf("", ",\"startAgentEnabled\":false", ",\"startAgentEnabled\":true")
            .map { 200 to """{"protocolVersion":1,"revision":"r"$it}""" }
        serve(responses) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            for (enabled in listOf(false, false, true)) {
                assertEquals(enabled, transport.fetch(endpoint).startAgentEnabled)
            }
        }
    }

    @Test fun snapshotReadsTerminalInputCapabilityAndDefaultsToFalse() {
        val responses = listOf("", ",\"terminalInputEnabled\":false", ",\"terminalInputEnabled\":true")
            .map { 200 to """{"protocolVersion":1,"revision":"r"$it}""" }
        serve(responses) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            for (enabled in listOf(false, false, true)) {
                assertEquals(enabled, transport.fetch(endpoint).terminalInputEnabled)
            }
        }
    }

    @Test fun projectCapabilityDefaultsOffAndMustBeABoolean() {
        fun snapshot(field: String) = 200 to """{"protocolVersion":1,"revision":"r"$field}"""
        serve(listOf(snapshot(""), snapshot(",\"openProjectEnabled\":true"),
            snapshot(",\"openProjectEnabled\":\"true\""), snapshot(",\"openProjectEnabled\":null"))) { endpoint ->
            val transport = transport(1000)
            assertFalse(transport.fetch(endpoint).openProjectEnabled)
            assertTrue(transport.fetch(endpoint).openProjectEnabled)
            repeat(2) { expectFailure(ConnectionError.PROTOCOL) { transport.fetch(endpoint) } }
        }
    }

    @Test fun closeCapabilityIsStrictAndOnlyVerifiedPiRowsExposeAnInstance() {
        val instance = "a".repeat(32)
        fun snapshot(field: String) = 200 to """{"protocolVersion":1,"revision":"r"$field,"workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"work","panes":[
                {"windowId":"@1","paneId":"%1","mode":"pi","piInstanceId":"$instance"},
                {"windowId":"@1","paneId":"%2","mode":"pi","piInstanceId":"${instance.uppercase()}"},
                {"windowId":"@2","paneId":"%3","mode":"terminal","piInstanceId":"$instance"}
            ]}}}"""
        serve(listOf(snapshot(""), snapshot(",\"closePaneEnabled\":true"), snapshot(",\"closePaneEnabled\":\"true\""),
            snapshot(",\"closePaneEnabled\":null"), snapshot(",\"closePaneEnabled\":true,\"closePaneEnabled\":true"))) { endpoint ->
            val transport = transport(1000)
            assertFalse(transport.fetch(endpoint).closePaneEnabled)
            val enabled = transport.fetch(endpoint)
            assertTrue(enabled.closePaneEnabled)
            assertEquals(listOf(instance, null, null), (enabled.workspace as Workspace.Ready).panes.map { it.piInstanceId })
            repeat(3) { expectFailure(ConnectionError.PROTOCOL) { transport.fetch(endpoint) } }
        }
    }

    @Test fun closePostsExactConfirmationAndDoesNotReplayUncertainty() {
        val requests = mutableListOf<String>()
        val instance = "a".repeat(32)
        val codes = listOf(503, 204, 403, 409, 422)
        val outcomes = listOf(ChangeOutcome.UNCERTAIN, ChangeOutcome.APPLIED, ChangeOutcome.REJECTED,
            ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.LAST_PANE)
        serve(codes.map { it to "" }, requests, extraHeaders = { index ->
            if (index == 0) "Retry-After: 0\r\n" else ""
        }) { endpoint ->
            val transport = transport(1000)
            for ((index, outcome) in outcomes.withIndex()) {
                val close = if (index == 0) ClosePaneTarget(endpoint, target, "bridge", instance, ClosePaneImpact.PANE)
                    else ClosePaneTarget(endpoint, target, "bridge", null, ClosePaneImpact.WINDOW)
                assertEquals(outcome, transport.closePane(close))
            }
        }
        assertEquals(codes.size, requests.size)
        for ((index, request) in requests.withIndex()) {
            val modeFields = if (index == 0) """"mode":"pi","instanceId":"$instance","closesWindow":false"""
                else """"mode":"terminal","closesWindow":true"""
            assertWorkspacePost(request, "close-pane", terminalTargetJson.dropLast(1) + ",\"bridgeRevision\":\"bridge\",$modeFields}")
        }
    }

    @Test fun projectFoldersUseExactJsonAndPreserveOpaqueIds() {
        val requests = mutableListOf<String>()
        val id = "  π/./opaque  "
        val response = """{"folders":[{"id":"$id","name":"π folder"}]}"""
        serve(listOf(200 to response, 200 to """{"folders":[]}"""), requests) { endpoint ->
            val transport = transport(1000)
            runBlocking {
                assertEquals(listOf(ProjectFolder(id, "π folder")), transport.listProjectFolders(endpoint, ""))
                assertEquals(emptyList<ProjectFolder>(), transport.listProjectFolders(endpoint, id))
            }
        }
        assertEquals(2, requests.size)
        for ((request, folderId) in requests.zip(listOf("", id))) {
            assertWorkspacePost(request, "list-project-folders", """{"folderId":"$folderId"}""")
        }
    }

    @Test fun projectFolderListsRejectMalformedOrOversizedResultsAndUnavailableRoutes() {
        val oversizedId = "π".repeat(2049)
        val oversizedList = (1..513).joinToString(",") { """{"id":"$it","name":"dir"}""" }
        val responses = listOf(
            403 to "", 204 to "", 200 to """{"folders":[{"id":"","name":"root"}]}""",
            200 to """{"folders":[{"id":1,"name":"dir"}]}""",
            200 to """{"folders":[{"id":"id","id":"other","name":"dir"}]}""",
            200 to """{"folders":[{"id":"id","name":"one"},{"id":"id","name":"two"}]}""",
            200 to """{"folders":[{"id":"$oversizedId","name":"dir"}]}""",
            200 to """{"folders":[$oversizedList]}""",
        )
        serve(responses) { endpoint ->
            val transport = transport(1000)
            runBlocking {
                repeat(responses.size) {
                    try {
                        transport.listProjectFolders(endpoint, "")
                        fail("Expected a rejected folder list at index $it")
                    } catch (_: WireProtocolException) {
                    }
                }
            }
        }
    }

    @Test fun projectLaunchBindsExactSessionWithoutFollowingRedirectsOrRetrying503() {
        val requests = mutableListOf<String>()
        val session = SessionTarget("$0", "generation-1")
        val responses = listOf(503 to "", 307 to "", 409 to "", 403 to "", 204 to "")
        serve(responses, requests, extraHeaders = { index ->
            when (index) {
                0 -> "Retry-After: 0\r\n"
                1 -> "Location: /wrong-target\r\n"
                else -> ""
            }
        }) { endpoint ->
            val transport = transport(1000)
            val expected = listOf(ChangeOutcome.UNCERTAIN, ChangeOutcome.UNCERTAIN, ChangeOutcome.TARGET_UNAVAILABLE,
                ChangeOutcome.REJECTED, ChangeOutcome.APPLIED)
            expected.forEachIndexed { index, outcome ->
                val folderId = if (index == expected.lastIndex) "" else "opaque π $index"
                assertEquals(outcome, transport.openProject(endpoint, session, folderId))
            }
            assertEquals(ChangeOutcome.REJECTED, transport.openProject(endpoint, session, "π".repeat(2049)))
        }
        assertEquals(responses.size, requests.size)
        requests.forEachIndexed { index, request ->
            val folderId = if (index == requests.lastIndex) "" else "opaque π $index"
            assertWorkspacePost(request, "open-project", """{"folderId":"$folderId","sessionId":"$0","generation":"generation-1"}""")
        }
    }

    private fun assertWorkspacePost(request: String, action: String, body: String) {
        assertEquals("POST /v1/workspace/$action HTTP/1.1", request.lineSequence().first())
        assertTrue(request.lineSequence().any { it.equals("Content-Type: application/json", ignoreCase = true) })
        assertEquals(Json.parseToJsonElement(body), Json.parseToJsonElement(request.substringAfter("\r\n\r\n")))
    }

    @Test fun terminalReadChecksTheTargetAndPreservesBoundedPlainText() {
        val requests = mutableListOf<String>()
        val output = "π".repeat(32 * 1024 - 1) + " \n"
        serve(listOf(200 to output, 423 to "", 409 to "", 503 to "", 200 to "$output!"), requests,
            contentType = "text/plain; charset=utf-8", chunked = true) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            for (expected in listOf(TerminalRead.Output(output), TerminalRead.PiDetected,
                TerminalRead.TargetUnavailable, TerminalRead.Unavailable, TerminalRead.Unavailable)) {
                assertEquals(expected, transport.readTerminal(endpoint, target))
            }
        }
        assertEquals(5, requests.size)
        for (request in requests) {
            assertEquals("POST /v1/workspace/read-pane HTTP/1.1", request.lineSequence().first())
            assertTrue(request.lineSequence().any { it.equals("X-Glowkin-Terminal: 1", ignoreCase = true) })
            assertTrue(request.lineSequence().any { it.equals("Cache-Control: no-cache, no-store", ignoreCase = true) })
            assertEquals(Json.parseToJsonElement(terminalTargetJson), Json.parseToJsonElement(request.substringAfter("\r\n\r\n")))
        }
        serve(listOf(200 to "{}")) { endpoint ->
            assertEquals(TerminalRead.Unavailable, transport(1000).readTerminal(endpoint, target))
        }
    }

    @Test fun terminalInputUsesTaggedCommandsAndKeysWithoutReplay() {
        val requests = mutableListOf<String>()
        serve(listOf(503 to "", 403 to "", 409 to "", 204 to "", 204 to ""), requests, extraHeaders = { index ->
            if (index == 0) "Retry-After: 0\r\n" else ""
        }) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            assertEquals(ChangeOutcome.UNCERTAIN, transport.sendTerminalCommand(endpoint, target, "echo π"))
            assertEquals(ChangeOutcome.REJECTED, transport.sendTerminalKey(endpoint, target, TerminalInputKey.ESCAPE))
            assertEquals(ChangeOutcome.TARGET_UNAVAILABLE, transport.sendTerminalKey(endpoint, target, TerminalInputKey.DOWN))
            assertEquals(ChangeOutcome.APPLIED, transport.sendTerminalKey(endpoint, target, TerminalInputKey.ENTER))
            assertEquals(ChangeOutcome.APPLIED, transport.sendTerminalKey(endpoint, target, TerminalInputKey.CTRL_C))
        }
        val inputs = listOf(
            """{"command":"echo π"}""", """{"key":"escape"}""", """{"key":"down"}""", """{"key":"enter"}""", """{"key":"ctrl-c"}""",
        )
        assertEquals(inputs.size, requests.size)
        for ((request, input) in requests.zip(inputs)) {
            assertEquals("POST /v1/workspace/send-input HTTP/1.1", request.lineSequence().first())
            val expected = terminalTargetJson.dropLast(1) + ",\"input\":$input}"
            assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(request.substringAfter("\r\n\r\n")))
        }
    }

    @Test fun optionalFolderMetadataPreservesExactValuesAndDoesNotInvalidateInventory() {
        val valid = """{"key":"  opaque ","name":"shared π","future":{"value":1}}"""
        val root = """{"key":"root","name":"/"}"""
        val values = listOf(null, valid, root, "null", "[]", "123", "{}",
            """{"key":"","name":"folder"}""",
            """{"key":1,"name":"folder"}""",
            """{"key":"id","name":"  "}""",
            """{"key":"id","name":"parent/folder"}""",
            """{"key":"id","name":false}""",
            """{"key":"id","key":"other","name":"folder"}""",
        )
        val panes = values.mapIndexed { index, value ->
            val folder = value?.let { ",\"folder\":$it" }.orEmpty()
            """{"windowId":"@$index","name":"window $index","paneId":"%$index"$folder}"""
        }
        val body = """{"protocolVersion":1,"revision":"r","paneInputEnabled":true,"workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session",
            "panes":[${panes.joinToString()}]}}}"""
        serve(listOf(200 to body)) { endpoint ->
            val snapshot = transport(timeoutMillis = 1000).fetch(endpoint)
            val workspace = snapshot.workspace as Workspace.Ready
            assertEquals(values.mapIndexed { index, value ->
                val folder = when (value) {
                    valid -> WorkspaceFolder("  opaque ", "shared π")
                    root -> WorkspaceFolder("root", "/")
                    else -> null
                }
                WorkspacePane("@$index", "window $index", "%$index", folder)
            }, workspace.panes)
        }
    }

    @Test fun optionalActivityIsMappedPerPane() {
        val observed = listOf(
            "busy" to PaneActivity.BUSY, "idle" to PaneActivity.IDLE, "done" to PaneActivity.DONE,
            "needs_input" to PaneActivity.NEEDS_INPUT, "permission" to PaneActivity.PERMISSION,
        ).map { (wire, domain) -> "\"$wire\"" to domain }
        val values = observed + listOf(null, "\"working\"", "null", "123", "false", "{}", "[]").map { it to null }
        val panes = values.mapIndexed { index, (wire, _) ->
            val activity = wire?.let { ",\"activity\":$it" }.orEmpty()
            """{"windowId":"@$index","name":"window $index","paneId":"%$index"$activity}"""
        }
        val body = """{"protocolVersion":1,"revision":"r","workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session",
            "panes":[${panes.joinToString()}]}}}"""
        serve(listOf(200 to body)) { endpoint ->
            val workspace = transport(timeoutMillis = 1000).fetch(endpoint).workspace as Workspace.Ready
            val expected = values.mapIndexed { index, (_, activity) ->
                WorkspacePane("@$index", "window $index", "%$index", activity = activity)
            }
            assertEquals(expected, workspace.panes)
        }
    }

    @Test fun siblingPanesPreserveWindowNameAndIndependentMetadata() {
        val body = """{"protocolVersion":1,"revision":"r","workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session","panes":[
                {"windowId":"@1","name":"build π","paneId":"%1","mode":"pi","topic":"Review π changes","unread":true},
                {"windowId":"@1","name":"build π","paneId":"%2","topic":"Update tests","eligible":false},
                {"windowId":"@3","name":"legacy","paneId":"%3"},
                {"windowId":"@4","name":"shell","paneId":"%4","mode":"terminal","topic":42}
            ]}}}"""
        serve(listOf(200 to body)) { endpoint ->
            val workspace = transport(timeoutMillis = 1000).fetch(endpoint).workspace as Workspace.Ready
            assertEquals(listOf(
                WorkspacePane("@1", "build π", "%1", unread = true, mode = PaneMode.PI, topic = "Review π changes"),
                WorkspacePane("@1", "build π", "%2", topic = "Update tests", eligible = false),
                WorkspacePane("@3", "legacy", "%3"),
                WorkspacePane("@4", "shell", "%4", mode = PaneMode.TERMINAL),
            ), workspace.panes)
        }
    }

    @Test fun optionalPaneNamesAndTerminalDirectoriesPreservePaneTargets() {
        val body = """{"protocolVersion":1,"revision":"r","workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session","panes":[
                {"windowId":"@1","paneId":"%1","mode":"terminal","workingDirectory":"/home/π repo ","folder":{"key":"repo","name":"project"}},
                {"windowId":"@1","name":"  ","paneId":"%2","mode":"terminal","eligible":false},
                {"windowId":"@1","name":" build π ","paneId":"%3","mode":"pi","workingDirectory":"/tmp"},
                {"windowId":"@2","paneId":"%4","workingDirectory":"/tmp"}
            ]}}}"""
        serve(listOf(200 to body, 200 to body.replace("/home/π repo ", "/"))) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            val workspace = transport.fetch(endpoint).workspace as Workspace.Ready
            val terminal = WorkspacePane("@1", null, "%1", WorkspaceFolder("repo", "project"),
                mode = PaneMode.TERMINAL, workingDirectory = "/home/π repo ")
            assertEquals(listOf(
                terminal,
                WorkspacePane("@1", null, "%2", mode = PaneMode.TERMINAL, eligible = false),
                WorkspacePane("@1", " build π ", "%3", mode = PaneMode.PI),
                WorkspacePane("@2", null, "%4"),
            ), workspace.panes)
            val target = PaneTarget(SessionTarget("\$0", "g"), "@1", "%1")
            assertEquals(terminal, workspace.findPane(target))
            val updated = transport.fetch(endpoint).workspace as Workspace.Ready
            assertEquals(terminal.copy(workingDirectory = "/"), updated.findPane(target))
        }
    }

    @Test fun malformedTerminalDirectoriesDoNotInvalidatePanes() {
        val invalid = listOf("null", "{}", "[]", "42", "false", "\"\"", "\"relative/path\"",
            """"/line\nbreak"""", """"/control\u0085"""", """"/line\u2028separator"""", """"/paragraph\u2029separator"""",
        )
        val panes = invalid.mapIndexed { index, value ->
            """{"windowId":"@1","paneId":"%$index","mode":"terminal","workingDirectory":$value}"""
        }
        val body = """{"protocolVersion":1,"revision":"r","workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session",
            "panes":[${panes.joinToString()}]}}}"""
        serve(listOf(200 to body)) { endpoint ->
            val workspace = transport(timeoutMillis = 1000).fetch(endpoint).workspace as Workspace.Ready
            assertEquals(invalid.indices.map { WorkspacePane("@1", null, "%$it", mode = PaneMode.TERMINAL) },
                workspace.panes)
        }
    }

    @Test fun optionalModeDefaultsToUnknownAndDoesNotOverrideEligibility() {
        val body = """{"protocolVersion":1,"revision":"r","workspace":{
            "status":"ready","session":{"id":"${'$'}0","generation":"g","name":"session","panes":[
                {"windowId":"@1","name":"shell","paneId":"%1","mode":"terminal","folder":{"key":"1","name":"repo"}},
                {"windowId":"@2","name":"chat","paneId":"%2","mode":"pi"},
                {"windowId":"@3","name":"legacy","paneId":"%3"},
                {"windowId":"@4","name":"future","paneId":"%4","mode":"future"},
                {"windowId":"@5","name":"malformed","paneId":"%5","mode":{}},
                {"windowId":"@6","name":"blocked","paneId":"%6","mode":"terminal","eligible":false}
            ]}}}"""
        serve(listOf(200 to body)) { endpoint ->
            val panes = (transport(timeoutMillis = 1000).fetch(endpoint).workspace as Workspace.Ready).panes
            assertEquals(listOf(PaneMode.TERMINAL, PaneMode.PI) + List(3) { PaneMode.UNKNOWN } + PaneMode.TERMINAL,
                panes.map { it.mode })
            assertFalse(panes.last().eligible)
            assertEquals(WorkspaceFolder("1", "repo"), panes.first().folder)
        }
    }

    @Test fun readyInventoryRequiresPanesWithExactIdsAndBooleanEligibility() {
        val valid = """{"windowId":"@1","paneId":"%2","name":"build"}"""
        val inventories = listOf(
            """"windows":[$valid]""",
            """"panes":[{"id":"@1","paneId":"%2","name":"build"}]""",
            """"panes":[{"windowId":"@1","name":"build"}]""",
            """"panes":[{"windowId":"@1","paneId":"%2","name":{}}]""",
            """"panes":[${valid.replace("@1", "%1")}]""",
            """"panes":[${valid.replace("%2", "@2")}]""",
            """"panes":[${valid.dropLast(1)},"eligible":"false"}]""",
            """"panes":[${valid.dropLast(1)},"eligible":null}]""",
            """"panes":[${valid.dropLast(1)},"eligible":false,"eligible":true}]""",
        )
        val responses = inventories.map { inventory ->
            200 to """{"protocolVersion":1,"revision":"r","workspace":{"status":"ready",
                "session":{"id":"${'$'}0","generation":"g","name":"session",$inventory}}}"""
        }
        serve(responses) { endpoint ->
            val transport = transport(timeoutMillis = 1000)
            repeat(responses.size) { expectFailure(ConnectionError.PROTOCOL) { transport.fetch(endpoint) } }
        }
    }

    @Test fun invalidOrIncompatibleSnapshotsNeverCountAsConnected() {
        for ((status, body) in listOf(
            200 to "not json",
            200 to "{}",
            200 to """{"protocolVersion":1,"revision":"r","future":{"a":1 "b":2}}""",
            200 to """{"protocolVersion":1,"revision":"r","future":[1 2]}""",
            201 to """{"protocolVersion":1,"revision":"r"}""",
            200 to """{"protocolVersion":2,"revision":"r"}""",
            200 to """{"protocolVersion":"1","revision":"r"}""",
            200 to """{"protocolVersion":1.5,"revision":"r"}""",
            200 to """{"protocolVersion":1,"revision":""}""",
            200 to """{"protocolVersion":1,"revision":17}""",
            200 to """{"protocolVersion":1,"revision":null}""",
            200 to """{"protocolVersion":1,"revision":"r","paneInputEnabled":"true"}""",
            200 to """{"protocolVersion":1,"revision":"r","paneInputEnabled":1}""",
            200 to """{"protocolVersion":1,"revision":"r","paneInputEnabled":null}""",
            200 to """{"protocolVersion":1,"revision":"r","paneInputEnabled":false,"paneInputEnabled":true}""",
            200 to """{"protocolVersion":1,"revision":"r","terminalInputEnabled":"true"}""",
            200 to """{"protocolVersion":1,"revision":"r","terminalInputEnabled":null}""",
            200 to """{"protocolVersion":1,"revision":"r","terminalInputEnabled":false,"terminalInputEnabled":true}""",
            404 to """{"protocolVersion":1,"revision":"r"}"""
        )) {
            serve(listOf(status to body)) { endpoint ->
                expectFailure(ConnectionError.PROTOCOL) {
                    transport(timeoutMillis = 1000).fetch(endpoint)
                }
            }
        }
    }

    @Test fun chatAdapterPreservesExactTargetsAndDistinguishesReadAndEditOutcomes() {
        val requests = mutableListOf<String>()
        val target = PaneTarget(SessionTarget("\$0", "123-456"), "@1", "%2")
        val snapshot = """{"instanceId":"pi","draftRevision":"r1","draft":"pc","messages":[{"id":"t1","role":"tool","text":"line","tool":"read"}],"subagents":null,"activity":"working","queued":true,"inputEnabled":true}"""
        val responses = listOf(200 to snapshot) + listOf(404, 410, 409, 503, 204, 403, 409, 503).map { it to "" }
        serve(responses, requests) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            val available = transport.readPiChat(endpoint, target, null) as PiChatRead.Available
            val chat = available.snapshot
            assertEquals(listOf(ChatMessage("t1", ChatRole.TOOL, "line", "read")), chat.messages)
            assertNull(chat.subagents)
            assertTrue(chat.queued)
            for (result in listOf(PiChatRead.Unsupported, PiChatRead.Exited, PiChatRead.Conflict, PiChatRead.Unavailable)) {
                assertEquals(result, transport.readPiChat(endpoint, target, chat.instanceId))
            }
            val edit = PiDraftEdit(PiDraftPermit(chat.editableDraft!!), "phone\n\tdraft")
            for (result in listOf(ChangeOutcome.APPLIED, ChangeOutcome.REJECTED, ChangeOutcome.TARGET_UNAVAILABLE,
                ChangeOutcome.UNCERTAIN)) {
                assertEquals(result, transport.editPiDraft(endpoint, target, "bridge-one", edit))
            }
        }
        for ((index, request) in requests.withIndex()) {
            val path = if (index < 5) "read-pi-chat" else "edit-pi-draft"
            assertEquals("POST /v1/workspace/$path HTTP/1.1", request.lineSequence().first())
            assertFalse(request.contains("Transfer-Encoding:", ignoreCase = true))
            assertTrue(request.lineSequence().any { it.equals("Content-Type: application/json", ignoreCase = true) })
            val body = Json.parseToJsonElement(request.substringAfter("\r\n\r\n")).jsonObject
            assertEquals("\$0", body.getValue("sessionId").jsonPrimitive.content)
            assertEquals("123-456", body.getValue("generation").jsonPrimitive.content)
            assertEquals("@1", body.getValue("windowId").jsonPrimitive.content)
            assertEquals("%2", body.getValue("paneId").jsonPrimitive.content)
            if (index == 0) assertFalse(body.containsKey("instanceId")) else assertEquals("pi", body.getValue("instanceId").jsonPrimitive.content)
            if (index >= 5) {
                assertEquals("r1", body.getValue("draftRevision").jsonPrimitive.content)
                assertEquals("bridge-one", body.getValue("bridgeRevision").jsonPrimitive.content)
                assertEquals("phone\n\tdraft", body.getValue("text").jsonPrimitive.content)
            }
        }
    }

    @Test fun chatAdapterBoundsStreamedResponsesAndFailsClosedOnMalformedData() {
        val base = """{"instanceId":"pi","draftRevision":"r1","draft":null,"messages":[],"subagents":[],"activity":"compacting","queued":false,"inputEnabled":true,"future":""}"""
        val exactLimit = base.replace("\"future\":\"\"", "\"future\":\"${"x".repeat(256 * 1024 - base.length)}\"")
        val duplicate = base.replace("\"queued\":false", "\"queued\":false,\"queued\":true")
        val missingDraft = base.replace("\"draft\":null,", "")
        val responses = listOf(exactLimit, "$exactLimit ", duplicate, missingDraft).map { 200 to it }
        serve(responses, chunked = true) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            val target = PaneTarget(SessionTarget("\$0", "123-456"), "@1", "%2")
            val snapshot = (transport.readPiChat(endpoint, target, null) as PiChatRead.Available).snapshot
            assertNull(snapshot.draft)
            assertEquals(emptyList<String>(), snapshot.subagents)
            repeat(3) { assertEquals(PiChatRead.Unavailable, transport.readPiChat(endpoint, target, null)) }
        }
    }

    @Test fun refusedConnectionMapsToActionableUnreachableError() {
        val port = ServerSocket(0).use { it.localPort }
        expectFailure(ConnectionError.UNREACHABLE) {
            transport(timeoutMillis = 500).fetch(Endpoint.parse("127.0.0.1", port))
        }
    }

    @Test fun sendNeverFollowsRedirectsOrReplaysAfterRetryAfterZero() {
        val requests = mutableListOf<String>()
        val draft = PiSendDraft(PiDraftBasis("pi", "r1", "send π"), "epoch")
        serve(listOf(503 to "", 307 to "", 204 to ""), requests, extraHeaders = { index ->
            when (index) {
                0 -> "Retry-After: 0\r\n"
                1 -> "Location: /wrong-target\r\n"
                else -> ""
            }
        }) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            repeat(2) { assertEquals(PiSendOutcome.UNCERTAIN, transport.sendPiDraft(endpoint, target, "bridge-one", draft)) }
            assertEquals(PiSendOutcome.HANDED_TO_PI, transport.sendPiDraft(endpoint, target, "bridge-one", draft))
        }
        assertEquals(3, requests.size)
        requests.forEach { request ->
            assertEquals("POST /v1/workspace/send-pi-draft HTTP/1.1", request.lineSequence().first())
            val body = Json.parseToJsonElement(request.substringAfter("\r\n\r\n")).jsonObject
            assertEquals("send π", body.getValue("text").jsonPrimitive.content)
            assertFalse(body.containsKey("epoch"))
        }
    }

    @Test fun newSessionPostsOnlyTheExactTargetAndNeverFollowsRedirectsOrReplays() {
        val requests = mutableListOf<String>()
        serve(listOf(503 to "", 307 to "", 204 to ""), requests, extraHeaders = { index ->
            when (index) {
                0 -> "Retry-After: 0\r\n"
                1 -> "Location: /wrong-target\r\n"
                else -> ""
            }
        }) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            repeat(2) { assertEquals(PiNewSessionOutcome.UNCERTAIN, transport.newPiSession(endpoint, target, "bridge", "pi")) }
            assertEquals(PiNewSessionOutcome.ACCEPTED, transport.newPiSession(endpoint, target, "bridge", "pi"))
        }
        assertEquals(3, requests.size)
        for (request in requests) {
            assertEquals("POST /v1/workspace/new-pi-session HTTP/1.1", request.lineSequence().first())
            assertTrue(request.lineSequence().any { it.equals("Content-Type: application/json", ignoreCase = true) })
            val fields = Json.parseToJsonElement(request.substringAfter("\r\n\r\n")).jsonObject
            assertEquals(mapOf("sessionId" to target.session.id, "generation" to target.session.generation,
                "windowId" to target.windowId, "paneId" to target.paneId, "instanceId" to "pi", "bridgeRevision" to "bridge"),
                fields.mapValues { (_, value) -> value.jsonPrimitive.also { assertTrue(it.isString) }.content })
        }
    }

    @Test fun newSessionResponseSeparatesAcceptanceDefinitiveRejectionsAndUncertainty() {
        for ((code, outcome) in mapOf(
            204 to PiNewSessionOutcome.ACCEPTED,
            400 to PiNewSessionOutcome.INVALID, 413 to PiNewSessionOutcome.INVALID, 415 to PiNewSessionOutcome.INVALID,
            403 to PiNewSessionOutcome.DISABLED, 404 to PiNewSessionOutcome.UNSUPPORTED,
            409 to PiNewSessionOutcome.BLOCKED, 410 to PiNewSessionOutcome.EXITED,
        )) assertEquals(outcome, piNewSessionOutcome(code))
        for (code in listOf(null, 503, 502, 500, 200)) assertEquals(PiNewSessionOutcome.UNCERTAIN, piNewSessionOutcome(code))
    }

    @Test fun startAgentSendsOnlyTheAnchorAndNeverReplaysAnUnconfirmedLaunch() {
        val requests = mutableListOf<String>()
        serve(listOf(503 to "", 204 to "", 409 to "", 403 to ""), requests,
            extraHeaders = { index -> if (index == 0) "Retry-After: 0\r\n" else "" }) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            for (outcome in listOf(ChangeOutcome.UNCERTAIN, ChangeOutcome.APPLIED,
                ChangeOutcome.TARGET_UNAVAILABLE, ChangeOutcome.REJECTED)) {
                assertEquals(outcome, transport.startAgent(endpoint, target))
            }
        }
        assertEquals(4, requests.size)
        for (request in requests) {
            assertEquals("POST /v1/workspace/start-agent HTTP/1.1", request.lineSequence().first())
            val body = Json.parseToJsonElement(request.substringAfter("\r\n\r\n")).jsonObject
            assertEquals(mapOf("sessionId" to target.session.id, "generation" to target.session.generation,
                "windowId" to target.windowId, "paneId" to target.paneId), body.mapValues { it.value.jsonPrimitive.content })
        }
    }

    @Test fun mutationsAndUnsupportedFeedsReturnFromHeadersWithoutWaitingForBody() {
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val executor = Executors.newSingleThreadExecutor()
            val peer = executor.submit {
                for (status in listOf(403, 404)) {
                    server.accept().use { client ->
                        client.soTimeout = 3000
                        val input = client.getInputStream().buffered()
                        input.readRequest()
                        client.getOutputStream().write(("HTTP/1.1 $status Response\r\n" +
                            "Content-Length: 10000\r\nConnection: close\r\n\r\n").encodeToByteArray())
                        assertEquals(-1, input.read()) // No response body is sent.
                    }
                }
            }
            try {
                val endpoint = Endpoint.parse("127.0.0.1", server.localPort)
                val transport = transport(timeoutMillis = 10_000)
                val draft = PiSendDraft(PiDraftBasis("pi", "r1", "send"), "epoch")
                assertEquals(PiSendOutcome.INPUT_DISABLED, transport.sendPiDraft(endpoint, target, "bridge-one", draft))
                assertTrue(transport.openDraftFeed(endpoint, target, "bridge-one", "pi").read { fail("Unexpected frame") })
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test fun draftFeedDistinguishesBaselineDeltaAndExplicitNull() {
        val baseline = frame(",\"draft\":\"pc\"")
        val delta = frame("")
        val clear = frame(",\"draft\":null")
        val oversized = baseline + " ".repeat(256 * 1024 + 1 - baseline.length)
        val malformed = frame(",\"unknown\":true")
        val duplicate = frame(",\"dra\\u0066t\":\"ambiguous\",\"draft\":\"pc\"")
        val exactLimit = oversized.dropLast(1)
        val bodies = listOf("$exactLimit\n$delta\n$clear\n", "$delta\n", "$oversized\n", "$baseline\n$malformed\n", "$duplicate\n")
        val requests = mutableListOf<String>()
        serve(bodies.map { 200 to it } + (404 to ""), requests, contentType = "application/x-ndjson", chunked = true) { endpoint ->
            val transport = transport(timeoutMillis = 1500)
            val expected = listOf(listOf("pc", "pc", null), emptyList(), emptyList(), listOf("pc"), emptyList())
            for (texts in expected) {
                val frames = mutableListOf<PiDraftFrame>()
                assertFalse(transport.openDraftFeed(endpoint, target, "bridge-one", "pi").read(frames::add))
                assertEquals(texts, frames.map(PiDraftFrame::text))
            }
            assertTrue(transport.openDraftFeed(endpoint, target, "bridge-one", "pi").read { fail("Unexpected frame") })
        }
        assertEquals("POST /v1/workspace/stream-pi-draft HTTP/1.1", requests.first().lineSequence().first())
        assertTrue(requests.first().lineSequence().any { it.equals("Accept: application/x-ndjson", ignoreCase = true) })
    }

    @Test fun closingDraftFeedCancelsAReadWithoutWaitingForServerEof() {
        val received = CountDownLatch(1)
        val baseline = frame(",\"draft\":\"pc\"") + "\n"
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val executor = Executors.newFixedThreadPool(2)
            val peer = executor.submit {
                server.accept().use { client ->
                    client.soTimeout = 3000
                    client.getInputStream().buffered().readRequest()
                    client.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\n" +
                        "Content-Length: 10000\r\n\r\n$baseline").encodeToByteArray())
                    assertEquals(-1, client.getInputStream().read())
                }
            }
            val endpoint = Endpoint.parse("127.0.0.1", server.localPort)
            val feed = transport(timeoutMillis = 10_000).openDraftFeed(endpoint, target, "bridge-one", "pi")
            val read = executor.submit<Boolean> { feed.read { received.countDown() } }
            try {
                assertTrue(received.await(3, TimeUnit.SECONDS))
                feed.close()
                assertFalse(read.get(3, TimeUnit.SECONDS))
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                feed.close()
                executor.shutdownNow()
            }
        }
    }

    private val terminalTargetJson = """{"sessionId":"${'$'}0","generation":"123-456","windowId":"@1","paneId":"%2"}"""
    private val target = PaneTarget(SessionTarget("\$0", "123-456"), "@1", "%2")

    private fun frame(fields: String): String =
        """{"instanceId":"pi","draftRevision":"${"a".repeat(32)}","editable":false,"sendable":false$fields}"""

    private fun transport(timeoutMillis: Int) = HttpSnapshotTransport(BridgeHttp(timeoutMillis))

    private fun expectFailure(expected: ConnectionError, block: () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (failure: ConnectionFailure) {
            assertEquals(expected, failure.error)
        }
    }

    /** A real socket fixture; no mocked HTTP or Android networking methods. */
    private fun serve(
        responses: List<Pair<Int, String>>,
        requests: MutableList<String> = mutableListOf(),
        contentType: String = "application/json",
        chunked: Boolean = false,
        extraHeaders: (Int) -> String = { "" },
        block: (Endpoint) -> Unit
    ) {
        ServerSocket(0).use { server ->
            server.soTimeout = 3000
            val executor = Executors.newSingleThreadExecutor()
            val worker = executor.submit {
                for ((index, response) in responses.withIndex()) {
                    val (status, body) = response
                    server.accept().use { client ->
                        client.soTimeout = 3000
                        requests += client.getInputStream().buffered().readRequest()
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: ${bytes.size}"
                        val header = "HTTP/1.1 $status Response\r\nContent-Type: $contentType\r\n$framing\r\n${extraHeaders(index)}Connection: close\r\n\r\n"
                        client.getOutputStream().apply {
                            write(header.toByteArray(Charsets.US_ASCII))
                            if (chunked) {
                                for (offset in bytes.indices step 4096) {
                                    val size = minOf(4096, bytes.size - offset)
                                    write("${size.toString(16)}\r\n".toByteArray())
                                    write(bytes, offset, size)
                                    write("\r\n".toByteArray())
                                }
                                write("0\r\n\r\n".toByteArray())
                            } else write(bytes)
                            flush()
                        }
                    }
                }
            }
            try {
                block(Endpoint.parse("127.0.0.1", server.localPort))
                worker.get(5, TimeUnit.SECONDS)
            } finally {
                server.close()
                executor.shutdownNow()
                executor.awaitTermination(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun BufferedInputStream.readRequest(): String {
        val lines = generateSequence {
            buildString {
                while (true) {
                    val byte = read()
                    check(byte >= 0)
                    if (byte == '\n'.code) break
                    if (byte != '\r'.code) append(byte.toChar())
                }
            }.takeUnless(String::isEmpty)
        }.toList()
        val length = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.toInt() ?: 0
        val body = readNBytes(length)
        check(body.size == length)
        return lines.joinToString("\r\n") + "\r\n\r\n" + body.decodeToString(throwOnInvalidSequence = true)
    }

}
