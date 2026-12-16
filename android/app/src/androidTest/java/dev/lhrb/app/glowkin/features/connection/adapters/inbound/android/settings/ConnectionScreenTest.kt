package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings

import android.content.Context
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.lhrb.app.glowkin.MainActivity
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionViewModel
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ConnectionScreenTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun savedEndpointReconnectsToAnOverviewForAnOlderBridge() = withApp { server, scenario ->
        connect(server)
        awaitText("Agents")
        awaitText("This bridge does not report agents. Update the PC bridge to open Pi chat.")
        compose.onNodeWithText("Refresh").assertDoesNotExist()
        compose.onNodeWithText("Bridge revision: first").assertDoesNotExist()
        compose.onNodeWithText("Open shell").assertDoesNotExist()
        compose.onNodeWithText("Hostname or IP address").assertDoesNotExist()

        lateinit var retained: ConnectionViewModel
        scenario.onActivity { retained = ViewModelProvider(it)[ConnectionViewModel::class.java] }
        server.revision.set("after-recreation")
        scenario.recreate()
        scenario.onActivity { assertSame(retained, ViewModelProvider(it)[ConnectionViewModel::class.java]) }
        awaitText("Agents")
        openConnectionFromSettings()
        awaitText("Connected")
        awaitText("Bridge revision: after-recreation")
        compose.onNodeWithText("Saved endpoint: 127.0.0.1 · port ${server.port}").assertExists()
        compose.onNode(hasSetTextAction() and hasText("Hostname or IP address")).assertTextContains("127.0.0.1")
        compose.onNode(hasSetTextAction() and hasText("Port")).assertTextContains(server.port.toString())

        compose.onNodeWithContentDescription("Back to agents").performClick()
        awaitText("Agents")
        openConnectionFromSettings()
        click("Disconnect")
        awaitText("Disconnected")
        compose.onNodeWithContentDescription("Back to agents").assertDoesNotExist()
        awaitText("Stale snapshot — not current PC state")
        compose.onNodeWithText("Bridge revision: after-recreation").assertExists()
    }

    @Test fun setupRestoresAnUnsavedFormWithoutAnInAppBackDestination() = withApp { _, scenario ->
        val host = compose.onNode(hasSetTextAction() and hasText("Hostname or IP address"))
        val port = compose.onNode(hasSetTextAction() and hasText("Port"))
        host.performTextReplacement("bridge.example")
        port.performTextReplacement("9876")

        scenario.recreate()
        host.assertTextContains("bridge.example")
        port.assertTextContains("9876")
        compose.onNodeWithContentDescription("Back to agents").assertDoesNotExist()
    }

    @Test fun connectionShowsFailuresAndStaysOpenThroughAutomaticRecovery() = withApp { server, scenario ->
        server.failing = true
        connect(server)
        awaitFailure()
        server.failing = false
        awaitText("Agents")
        openConnectionFromSettings()
        awaitText("PC bridge")
        awaitText("Connected")

        server.failing = true
        awaitFailure()
        compose.onNodeWithContentDescription("Back to agents").assertDoesNotExist()
        server.failing = false
        awaitText("Connected")
        compose.onNodeWithText("Agents").assertDoesNotExist()
        scenario.recreate()
        awaitText("Connected")
        compose.onNodeWithText("Agents").assertDoesNotExist()

        click("Retry")
        awaitText("Agents")
    }

    private fun awaitFailure() = awaitText("This endpoint is not a compatible v1 bridge. Check the port and update or restart the PC bridge; then retry.")

    private fun connect(server: SnapshotServer) {
        compose.onNode(hasSetTextAction() and hasText("Hostname or IP address")).performTextReplacement("127.0.0.1")
        compose.onNode(hasSetTextAction() and hasText("Port")).performTextReplacement(server.port.toString())
        click("Save and connect")
    }

    private fun openConnectionFromSettings() {
        compose.onNodeWithText("Connection").assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Connection").assertIsDisplayed().performClick()
    }

    private fun click(text: String) = compose.onNodeWithText(text).performClick()

    private fun withApp(block: (SnapshotServer, ActivityScenario<MainActivity>) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().clear().commit())
        try {
            SnapshotServer().use { server ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario -> block(server, scenario) }
            }
        } finally {
            assertTrue(preferences.edit().clear().commit())
        }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private class SnapshotServer : AutoCloseable {
        val revision = AtomicReference("first")
        @Volatile var failing = false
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
                        while (!reader.readLine().isNullOrEmpty()) { }
                        check(request == "GET /v1/connection/snapshot HTTP/1.1") { "Unexpected request: $request" }
                        val body = """{"protocolVersion":${if (failing) 2 else 1},"revision":"${revision.get()}"}""".toByteArray()
                        client.getOutputStream().apply {
                            write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            write(body)
                            flush()
                        }
                    }
                }
            } catch (failure: SocketException) {
                if (!server.isClosed) throw failure
            }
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
