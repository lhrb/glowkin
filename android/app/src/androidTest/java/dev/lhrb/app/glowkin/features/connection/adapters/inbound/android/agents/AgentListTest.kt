package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import dev.lhrb.app.glowkin.MainActivity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AgentListTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun windowRowsKeepBridgeOrderAndDescribeWhatCanOpen() = withApp(longList = true) {
        val list = compose.onNode(hasScrollToIndexAction())
        val order = listOf("Window before 9", "Window before 10", "Window before 11")
        list.performScrollToNode(hasText(order.last())).performScrollToIndex(7)
        val tops = order.map { name ->
            compose.onNodeWithText(name).assertIsDisplayed().assertHasNoClickAction()
                .getUnclippedBoundsInRoot().top
        }
        assertTrue(tops.zipWithNext().all { (before, after) -> before < after })
        compose.onNodeWithText("Glowkin").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed().assertHasClickAction()

        list.performScrollToNode(hasText("Readable work"))
        val row = compose.onNodeWithText("Readable work")
        row.assertIsDisplayed().assertHasClickAction().performClick()
        awaitWindow("Exact work chat") // Fixture accepts only the exact session/window/pane.
    }

    @Test fun refreshShowsNewWindowsAndExplainsEmptyInventory() = withApp { server ->
        compose.onNodeWithText("Choose an agent to check for Pi chat.").assertIsDisplayed()
        compose.onNodeWithText("Preexisting editor").assertHasNoClickAction()
        compose.onNodeWithText("A tmux hook blocks access. Check the tmux configuration on the PC.").assertIsDisplayed()
        compose.onNodeWithText("Open shell").assertDoesNotExist()
        server.pcWindow = true
        click("Refresh")
        awaitWindow("New PC window")
        compose.onNodeWithText("New PC window").assertHasClickAction()
        server.pcWindow = false
        server.empty = true
        click("Refresh")
        awaitWindow("No agents or terminals found. Check the tmux session on the PC.")
        compose.onNodeWithText("Preexisting editor").assertDoesNotExist()
    }

    @Test fun groupsByExactFolderKeyAndMovesRowsWithoutChangingTheirTargets() = withApp(grouped = true) { server ->
        assertRowsInOrder("work (1)", "Preexisting editor", "Moving tests", "work (2)", "Other editor", "Ungrouped", "Hook-blocked pane")
        compose.onNode(hasText("work (1)") and isHeading()).assertIsDisplayed()
        compose.onNode(hasText("work (2)") and isHeading()).assertIsDisplayed()
        compose.onNodeWithText("Hook-blocked pane").assertHasNoClickAction()

        click("Preexisting editor")
        awaitWindow("Exact editor chat")
        compose.onNodeWithContentDescription("Back to agents").performClick()

        server.moved = true
        click("Refresh")
        compose.waitUntil(timeoutMillis = 10_000) {
            val heading = compose.onAllNodesWithText("work (2)").fetchSemanticsNodes().singleOrNull()
            val moving = compose.onAllNodesWithText("Moving tests").fetchSemanticsNodes().singleOrNull()
            heading != null && moving != null && heading.boundsInRoot.top < moving.boundsInRoot.top
        }
        assertRowsInOrder("work (1)", "Preexisting editor", "work (2)", "Other editor", "Moving tests", "Ungrouped", "Hook-blocked pane")
        click("Moving tests")
        awaitWindow("Exact moving chat")
    }

    @Test fun splitRowsOpenTheirExactPanesAndHookBlockedSiblingHasNoAction() = withApp(grouped = true) { server ->
        server.split = true
        click("Refresh")
        awaitWindow("Moss")
        compose.onNodeWithText("Fern").assertHasNoClickAction()

        click("Moss")
        awaitWindow("Exact sibling chat")
        openOnlyDetailAction("Conversation actions", "Close agent")
        cancelCloseConfirmation()
        compose.onNodeWithContentDescription("Back to agents").performClick()

        click("Preexisting editor")
        awaitWindow("Exact editor chat")
        compose.onNodeWithContentDescription("Conversation actions").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back to agents").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Connection").assertIsDisplayed().performClick()
        compose.onNodeWithText("PC bridge").assertIsDisplayed()
    }

    @Test fun agentAndTerminalRowsRevealCloseWithSwipeAndRequireConfirmation() = withApp(grouped = true) { server ->
        server.split = true
        click("Refresh")
        awaitWindow("Moss")
        assertSwipeClose("Moss")

        click("Terminals")
        assertSwipeClose(ShellPath)
    }

    @Test fun terminalActionsOfferOnlyCloseWhileTheBridgeAllowsIt() = withApp(grouped = true) { server ->
        server.split = true
        click("Refresh")
        awaitWindow("Moss")
        click("Terminals")
        click(ShellPath)
        awaitWindow(ShellOutput)
        openOnlyDetailAction("Terminal actions", "Close")
        cancelCloseConfirmation()

        server.closePaneEnabled = false
        awaitWindow(ShellOutputWithCloseDisabled)
        compose.onNodeWithContentDescription("Terminal actions").assertDoesNotExist()
    }

    @Test fun activityLabelsReplaceCanCheckWithoutChangingTheExactTarget() = withApp(grouped = true) { server ->
        val row = { status: String -> compose.onNode(hasText("Preexisting editor") and hasText(status)) }
        val progress = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
        row("Can check").assertHasClickAction()
        for ((activity, label) in listOf(
            "busy" to "Working", "idle" to "Idle", "done" to "Done",
            "needs_input" to "Needs input", "permission" to "Permission", "future" to "Can check",
        )) {
            server.editorActivity = activity
            click("Refresh")
            compose.waitUntil(timeoutMillis = 10_000) {
                compose.onAllNodes(hasText("Preexisting editor") and hasText(label)).fetchSemanticsNodes().isNotEmpty()
            }
            row(label).assertIsDisplayed().assertHasClickAction()
            if (activity == "busy") progress.assertIsDisplayed() else progress.assertDoesNotExist()
        }
        row("Can check").performClick()
        awaitWindow("Exact editor chat")
    }

    @Test fun retainsGroupedRowsWithoutClickActionsWhileWaitingForAFreshSnapshot() = withApp(grouped = true) { server ->
        server.editorActivity = "busy"
        click("Refresh")
        awaitWindow("Working")
        val pending = CountDownLatch(1)
        server.snapshotGate = pending
        try {
            click("Refresh")
            awaitWindow("Stale snapshot — not current PC state")
            compose.onNodeWithText("Working").assertDoesNotExist()
            assertRowsInOrder("Stale snapshot — not current PC state", "work (1)", "Preexisting editor", "Moving tests",
                "work (2)", "Other editor", "Ungrouped", "Hook-blocked pane")
            for (name in listOf("Preexisting editor", "Moving tests", "Other editor", "Hook-blocked pane")) {
                compose.onNodeWithText(name).assertHasNoClickAction()
            }
        } finally {
            server.editorActivity = null // Fresh snapshot no longer has a leased signal.
            pending.countDown()
        }
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodes(hasText("Preexisting editor") and hasText("Can check") and hasClickAction())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Stale snapshot — not current PC state").assertDoesNotExist()
    }

    @Test fun nonReadyWorkspaceExplainsTheBlockerAndOnlyOffersRefresh() = withApp { server ->
        for ((status, notice) in listOf(
            "no_session" to "Start a tmux session on the PC and run Pi in a pane.",
            "multiple_sessions" to "Glowkin supports one tmux session at a time. Manage sessions on the PC.",
            "unavailable" to "Cannot read tmux. Check that tmux and a session are running on the PC.",
        )) {
            server.workspaceStatus = status
            click("Refresh")
            awaitWindow(notice)
            compose.onNodeWithText(notice).assertIsDisplayed()
            compose.onNodeWithText("Open shell").assertDoesNotExist()
            compose.onNodeWithText("Preexisting editor").assertDoesNotExist()
            compose.onNodeWithText("Refresh").assertIsEnabled()
        }
    }

    @Test fun lastRowAndChatStayBelowPersistentSettingsAction() = withApp(longList = true) {
        val settings = compose.onNodeWithContentDescription("Settings")
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Window after 24"))
        val last = compose.onNodeWithText("Window after 24").assertIsDisplayed()
        val barBottom = settings.assertIsDisplayed().getUnclippedBoundsInRoot().bottom
        val lastBounds = last.getUnclippedBoundsInRoot()
        assertTrue(lastBounds.top >= barBottom)
        assertTrue(lastBounds.bottom <= list.getUnclippedBoundsInRoot().bottom)

        val window = compose.onNodeWithText("Readable work")
        list.performScrollToNode(hasText("Readable work"))
        val top = window.getUnclippedBoundsInRoot().top
        window.performClick()
        awaitWindow("Exact work chat")
        val chat = compose.onNodeWithText("Exact work chat").assertIsDisplayed()
        assertTrue(chat.getUnclippedBoundsInRoot().top >= barBottom)
        compose.onNodeWithContentDescription("Back to agents").performClick()
        window.assertIsDisplayed()
        assertEquals(top, window.getUnclippedBoundsInRoot().top)
    }

    @Test fun backFromWindowDetailRestoresScrollPosition() = withApp(longList = true) {
        val windowName = "Readable work"
        val window = compose.onNodeWithText(windowName)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(windowName))
        window.assertIsDisplayed()
        val top = window.getUnclippedBoundsInRoot().top

        window.performClick()
        awaitWindow("Exact work chat")
        compose.onNodeWithText(windowName).assertIsDisplayed()
        compose.onNodeWithText("Glowkin").assertDoesNotExist()

        pressBack()
        compose.onNodeWithText("Glowkin").assertIsDisplayed()
        compose.onNodeWithText("Exact work chat").assertDoesNotExist()
        window.assertIsDisplayed()
        assertEquals(top, window.getUnclippedBoundsInRoot().top)
    }

    private fun assertSwipeClose(label: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label))
        val row = compose.onNodeWithText(label).assertIsDisplayed()
        val close = compose.onNodeWithText("Close")
        compose.onNodeWithContentDescription("Pane actions for $label").assertDoesNotExist()
        close.assertIsNotDisplayed()

        row.performTouchInput { swipeLeft() }
        close.assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        row.performTouchInput { swipeRight() }
        close.assertIsNotDisplayed()

        row.performTouchInput { swipeLeft() }
        close.assertIsDisplayed().performTouchInput { click() }
        cancelCloseConfirmation()
    }

    private fun openOnlyDetailAction(description: String, label: String) {
        compose.onNodeWithContentDescription(description).assertIsDisplayed().performClick()
        val popupAction = hasAnyAncestor(isPopup()) and hasClickAction()
        compose.onAllNodes(popupAction).assertCountEquals(1)
        compose.onNode(popupAction and hasText(label)).assertIsDisplayed().performClick()
    }

    private fun cancelCloseConfirmation() {
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(inDialog and hasText("Close?")).assertIsDisplayed()
        compose.onNode(inDialog and hasText("Close")).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        compose.onNode(inDialog and hasText("Cancel")).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun assertRowsInOrder(vararg labels: String) {
        val tops = labels.map { name -> compose.onNodeWithText(name).assertIsDisplayed().getUnclippedBoundsInRoot().top }
        assertTrue(tops.zipWithNext().all { (before, after) -> before < after })
    }

    private fun withApp(longList: Boolean = false, grouped: Boolean = false, block: (WorkspaceServer) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().clear().commit())
        try {
            WorkspaceServer(longList, grouped).use { server ->
                ActivityScenario.launch(MainActivity::class.java).use {
                    compose.onNode(hasSetTextAction() and hasText("Hostname or IP address"))
                        .performTextReplacement("127.0.0.1")
                    compose.onNode(hasSetTextAction() and hasText("Port"))
                        .performTextReplacement(server.port.toString())
                    click("Save and connect")
                    awaitWindow("Preexisting editor")
                    block(server)
                }
            }
        } finally {
            assertTrue(preferences.edit().clear().commit())
        }
    }

    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    private fun awaitWindow(name: String) {
        compose.waitUntil(conditionDescription = "window '$name' is listed", timeoutMillis = 10_000) {
            compose.onAllNodesWithText(name, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private class WorkspaceServer(private val longList: Boolean, private val grouped: Boolean) : AutoCloseable {
        @Volatile var moved = false
        @Volatile var split = false
        @Volatile var closePaneEnabled = true
        @Volatile var editorActivity: String? = null
        @Volatile var snapshotGate: CountDownLatch? = null
        @Volatile var pcWindow = false
        @Volatile var empty = false
        @Volatile var workspaceStatus = "ready"
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val executor = Executors.newSingleThreadExecutor()
        private val worker = executor.submit {
            try {
                while (!server.isClosed) {
                    server.accept().use { client ->
                        client.soTimeout = 3000
                        val reader = client.getInputStream().bufferedReader()
                        val request = reader.readLine()
                        val headers = buildMap {
                            while (true) {
                                val line = reader.readLine()?.takeUnless { it.isEmpty() } ?: break
                                put(line.substringBefore(':').lowercase(), line.substringAfter(':').trim())
                            }
                        }
                        var contentType = "application/json"
                        val (status, body) = when (request) {
                            "GET /v1/connection/snapshot HTTP/1.1" -> {
                                snapshotGate?.await(8, TimeUnit.SECONDS)
                                "200 OK" to snapshot()
                            }
                            "POST /v1/workspace/read-pi-chat HTTP/1.1" -> {
                                val json = JSONObject(reader.readBody(headers))
                                val text = when {
                                    grouped && json.targets(0) -> "Exact editor chat"
                                    grouped && split && json.targets(0, 4) -> "Exact sibling chat"
                                    grouped && json.targets(2) -> "Exact moving chat"
                                    longList && json.targets(25) -> "Exact work chat"
                                    else -> error("Unexpected chat target: $json")
                                }
                                val instance = if (text == "Exact sibling chat") "a".repeat(32) else "pi"
                                "200 OK" to """{"instanceId":"$instance","draftRevision":"d","draft":null,
                                    "messages":[{"id":"m","role":"assistant","text":"$text"}],
                                    "subagents":null,"activity":"idle","queued":false,"inputEnabled":false}"""
                            }
                            "POST /v1/workspace/stream-pi-draft HTTP/1.1" -> {
                                val json = JSONObject(reader.readBody(headers))
                                check((grouped && (json.targets(0) || json.targets(2) || (split && json.targets(0, 4)))) ||
                                    (longList && json.targets(25))) {
                                    "Unexpected draft target: $json"
                                }
                                "404 Not Found" to ""
                            }
                            "POST /v1/workspace/read-pane HTTP/1.1" -> {
                                val json = JSONObject(reader.readBody(headers))
                                check(grouped && split && json.targets(4, 6)) { "Unexpected terminal target: $json" }
                                contentType = "text/plain; charset=utf-8"
                                // Mark the read after polling observes the revoked capability.
                                "200 OK" to if (closePaneEnabled) ShellOutput else ShellOutputWithCloseDisabled
                            }
                            else -> error("Unexpected request: $request")
                        }
                        val payload = body.toByteArray()
                        client.getOutputStream().apply {
                            write(("HTTP/1.1 $status\r\nContent-Type: $contentType\r\n" +
                                "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            write(payload)
                            flush()
                        }
                    }
                }
            } catch (failure: SocketException) {
                if (!server.isClosed) throw failure
            }
        }

        private fun JSONObject.targets(window: Int, pane: Int = window): Boolean =
            getString("sessionId") == "\$0" && getString("generation") == "first-generation" &&
                getString("windowId") == "@$window" && getString("paneId") == "%$pane"

        private fun snapshot(): String {
            if (grouped) {
                val secondKey = "opaque " // Distinct from "opaque", despite the same display name.
                val movingKey = if (moved) secondKey else "opaque"
                val activityField = editorActivity?.let { ",\"activity\":\"$it\"" }.orEmpty()
                val extraPanes = if (split) """
                    {"windowId":"@0","name":"Moss","paneId":"%4","mode":"pi","piInstanceId":"${"a".repeat(32)}","folder":{"key":"opaque","name":"work"}},
                    {"windowId":"@0","name":"Fern","paneId":"%5","folder":{"key":"opaque","name":"work"},"eligible":false},
                    {"windowId":"@4","paneId":"%6","mode":"terminal","workingDirectory":"$ShellPath"},
                """ else ""
                return """{"protocolVersion":1,"revision":"bridge","closePaneEnabled":${split && closePaneEnabled},
                    "workspace":{"status":"ready",
                    "session":{"id":"${'$'}0","name":"work","generation":"first-generation","panes":[
                    {"windowId":"@0","name":"Preexisting editor","paneId":"%0","folder":{"key":"opaque","name":"work"}$activityField},
                    $extraPanes
                    {"windowId":"@1","name":"Other editor","paneId":"%1","folder":{"key":"$secondKey","name":"work"}},
                    {"windowId":"@2","name":"Moving tests","paneId":"%2","folder":{"key":"$movingKey","name":"work"}},
                    {"windowId":"@3","paneId":"%3","name":"Hook-blocked pane","eligible":false}]}}}"""
            }
            val status = workspaceStatus
            if (status != "ready") {
                return """{"protocolVersion":1,"revision":"bridge","workspace":{"status":"$status"}}"""
            }
            val names = buildList {
                if (!empty) add("Preexisting editor")
                if (pcWindow) add("New PC window")
                if (longList) {
                    repeat(24) { add("Window before ${it + 1}") }
                    add("Readable work")
                    repeat(24) { add("Window after ${it + 1}") }
                }
            }
            val inventory = names.mapIndexed { index, name ->
                val eligibility = if (name == "Readable work" || name == "New PC window") "" else ",\"eligible\":false"
                """{"windowId":"@$index","paneId":"%$index","name":"$name"$eligibility}"""
            }
            return """{"protocolVersion":1,"revision":"bridge","workspace":{"status":"ready",
                "session":{"id":"${'$'}0","name":"work","generation":"first-generation",
                "panes":[${inventory.joinToString()}]}}}"""
        }

        private fun BufferedReader.readBody(headers: Map<String, String>): String {
            // The two fixture values and all JSON syntax are ASCII.
            fun readAscii(length: Int): String = buildString(length) {
                repeat(length) {
                    val value = read()
                    check(value >= 0) { "Incomplete POST body" }
                    append(value.toChar())
                }
            }
            if (headers["transfer-encoding"].equals("chunked", ignoreCase = true)) {
                return buildString {
                    while (true) {
                        val size = readLine().substringBefore(';').toInt(16)
                        if (size == 0) break
                        append(readAscii(size))
                        check(readLine() == "")
                    }
                }
            }
            return readAscii(headers.getValue("content-length").toInt())
        }

        override fun close() {
            server.close()
            try {
                worker.get(5, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                assertTrue("HTTP fixture did not terminate", executor.awaitTermination(5, TimeUnit.SECONDS))
            }
        }
    }
}

private const val ShellPath = "/fixtures/shell"
private const val ShellOutput = "Exact terminal output"
private const val ShellOutputWithCloseDisabled = "Close disabled; terminal still readable"
