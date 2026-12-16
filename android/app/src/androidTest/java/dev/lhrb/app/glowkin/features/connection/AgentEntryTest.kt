package dev.lhrb.app.glowkin.features.connection

import android.content.Context
import android.text.Spannable
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.lhrb.app.glowkin.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.io.IOException
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AgentEntryTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun unsupportedCandidateNeverReadsTerminalOrExposesRawControls() = withApp("true") { server, _ ->
        click("Pane A")
        compose.waitUntil(8_000) {
            server.captureCount > 0 || compose.onAllNodesWithText("No structured chat").fetchSemanticsNodes().isNotEmpty()
        }
        assertNoTerminal(server)
        awaitText("No structured chat")
        assertChatTarget(server.lastChatRead!!, "%1", null)
    }

    @Test fun unavailableRetriesThePinnedInstanceAndExitStopsUntilExplicitSelection() = withApp("true") { server, activity ->
        server.piChat = chat("Old draft", messages = listOf(chatUser("one", "Old conversation")))
        click("Pane A")
        awaitText("Old conversation")
        server.chatStatus = "503 Unavailable"
        awaitText("Pi conversation unavailable", substring = true)
        assertChatTarget(server.lastChatRead!!, "%1", "pi")
        val before = server.chatReadCount
        compose.waitUntil(8_000) { server.chatReadCount > before }
        assertChatTarget(server.lastChatRead!!, "%1", "pi")
        assertNoTerminal(server)

        server.chatStatus = "410 Gone"
        compose.waitUntil(8_000) {
            server.captureCount > 0 || compose.onAllNodesWithText("Pi exited").fetchSemanticsNodes().isNotEmpty()
        }
        assertNoTerminal(server)
        awaitText("Pi exited")
        val exitedReads = server.chatReadCount
        server.piChat = chat("New draft", messages = listOf(chatUser("two", "New conversation")))
            .put("instanceId", "replacement")
        server.chatStatus = null
        activity.moveToState(Lifecycle.State.CREATED)
        val snapshots = server.snapshotRequests
        activity.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(8_000) { server.snapshotRequests >= snapshots + 2 }
        assertEquals(exitedReads, server.chatReadCount)
        compose.onNodeWithText("Pi exited").assertIsDisplayed()
        compose.onNodeWithText("New conversation").assertDoesNotExist()
        assertNoTerminal(server)
        backToAgents()
        click("Pane B")
        awaitText("New conversation")
        assertChatTarget(server.lastChatRead!!, "%2", null)
    }

    @Test fun terminalDraftDoesNotCarryOverWhenThePaneBecomesPiChat() = withApp { server, activity ->
        server.paneBMode = "terminal"
        click("Terminals")
        awaitText(PaneBPath)
        click(PaneBPath)
        awaitText("TERMINAL_ONLY_MARKER")
        val command = compose.onNode(hasSetTextAction() and hasText("Command"))
        val terminalDraft = "echo terminal-only draft"
        command.performTextReplacement(terminalDraft)
        command.assertTextContains(terminalDraft)

        val pcDraft = "Existing PC draft"
        server.piChat = chat(pcDraft, messages = listOf(chatUser("message", "Pi conversation")))
            .put("instanceId", PaneBPiInstance)
        server.paneBMode = "pi"

        awaitText("Pi conversation")
        compose.waitUntil(conditionDescription = "Pi Send is enabled", timeoutMillis = 8_000) {
            compose.onAllNodes(hasContentDescription("Send") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        awaitDraft(activity, pcDraft)
        command.assertDoesNotExist()
        compose.onNodeWithText("TERMINAL_ONLY_MARKER").assertDoesNotExist()
        assertEquals("No automatic terminal input", 0, server.inputCount)
        assertEquals("No automatic Pi draft edit", 0, server.piEditCount)
        assertEquals("No automatic Pi send", 0, server.piSendCount)
    }

    private fun assertChatTarget(body: JSONObject, pane: String, instance: String?) {
        assertEquals(pane, body.getString("paneId"))
        assertEquals(if (pane == "%1") "@1" else "@2", body.getString("windowId"))
        assertEquals("\$0", body.getString("sessionId"))
        assertEquals("123-456", body.getString("generation"))
        if (instance == null) assertFalse(body.has("instanceId"))
        else assertEquals(instance, body.getString("instanceId"))
    }

    private fun assertNoTerminal(server: PaneServer) {
        assertEquals("No terminal capture requests", 0, server.captureCount)
        assertEquals("No raw input requests", 0, server.inputCount)
        assertEquals("No shell creation requests", 0, server.openCount)
        for (text in listOf("TERMINAL_ONLY_MARKER", "Open shell", "Insert text", "Enter", "Text to insert")) {
            compose.onNodeWithText(text).assertDoesNotExist()
        }
    }

    @Test fun selectionReadsBeforeTheNextWorkspacePoll() = withApp { server, _ ->
        server.holdChat = true
        val snapshots = server.snapshotRequests
        click("Pane A")
        val read = server.nextChat("%1")
        awaitText("Checking for Pi…")
        read.reply(chatMessage("First conversation"))
        assertEquals("selection must not wait for another snapshot", snapshots, read.snapshotRequests)
        awaitText("First conversation")
    }

    @Test fun reselectionDiscardsDelayedResponseEvenForTheSamePane() = withApp { server, _ ->
        server.holdChat = true
        click("Pane A")
        val old = server.nextChat("%1")
        backToAgents()
        click("Pane B")
        backToAgents()
        click("Pane A")
        old.reply(chatMessage("Obsolete A"))

        val fresh = server.nextChat("%1")
        compose.onNodeWithText("Obsolete A").assertDoesNotExist()
        fresh.reply(chatMessage("Fresh A"))
        awaitText("Fresh A")
    }

    @Test fun stopsReadsInBackgroundAndDropsThePreviousForegroundsDelivery() = withApp { server, activity ->
        server.holdChat = true
        click("Pane A")
        val old = server.nextChat("%1")
        activity.moveToState(Lifecycle.State.CREATED)
        old.reply(chatMessage("Previous foreground"))
        assertNull("background must not read chat", server.reads.poll(2300, TimeUnit.MILLISECONDS))

        activity.moveToState(Lifecycle.State.RESUMED)
        val current = server.nextChat("%1")
        compose.onNodeWithText("Previous foreground").assertDoesNotExist()
        current.reply(chatMessage("Current foreground"))
        awaitText("Current foreground")
    }

    @Test fun backReturnsToAgentsAndDiscardsAnInFlightRead() = withApp { server, activity ->
        server.holdChat = true
        click("Pane A")
        server.nextChat("%1").reply(chatMessage("Detail content"))
        awaitText("Detail content")
        val delayed = server.nextChat("%1", "pi")
        back(activity)
        delayed.reply(chatMessage("After Back"))
        awaitText("Agents")
        assertNull("Back must stop reads", server.reads.poll(2300, TimeUnit.MILLISECONDS))
        compose.onNodeWithText("After Back").assertDoesNotExist()
    }

    @Test fun connectionFromDetailClearsSelectionEvenWhenReturningWithBack() = withApp { server, activity ->
        server.holdChat = true
        click("Pane A")
        server.nextChat("%1").reply(chatMessage("Before Connection"))
        awaitText("Before Connection")
        val delayed = server.nextChat("%1", "pi")
        click("Connection")
        delayed.reply(chatMessage("After Connection"))
        awaitText("PC bridge")
        assertNull("Connection must stop reads", server.reads.poll(2300, TimeUnit.MILLISECONDS))

        back(activity)
        awaitText("Agents")
        compose.onNodeWithText("After Connection").assertDoesNotExist()
        assertNull("Leaving Connection must not reopen detail", server.reads.poll(2300, TimeUnit.MILLISECONDS))
    }

    @Test fun recreatedDetailKeepsTheOriginalPiBinding() = withApp { server, activity ->
        server.piChat = chatMessage("Original conversation")
        click("Pane A")
        awaitText("Original conversation")
        val reads = server.chatReadCount

        activity.recreate()
        compose.waitUntil(8_000) { server.chatReadCount > reads }
        assertChatTarget(server.lastChatRead!!, "%1", "pi")
        awaitText("Original conversation")
        back(activity)
        awaitText("Agents")
    }

    @Test fun restoredDetailWithoutItsControllerDoesNotOpenAConversation() = withApp { server, activity ->
        server.piChat = chatMessage("Original conversation")
        click("Pane A")
        awaitText("Original conversation")

        // Keep saved Activity state, but remove the in-memory binding as process death would.
        activity.moveToState(Lifecycle.State.CREATED)
        activity.onActivity { it.viewModelStore.clear() }
        val reads = server.chatReadCount
        val snapshots = server.snapshotRequests
        server.piChat = chatMessage("Replacement conversation").put("instanceId", "replacement")
        activity.recreate()
        activity.moveToState(Lifecycle.State.RESUMED)

        awaitText("Go back and select the agent again.")
        compose.waitUntil(8_000) { server.snapshotRequests >= snapshots + 2 }
        assertEquals(reads, server.chatReadCount)
        compose.onNodeWithText("Replacement conversation").assertDoesNotExist()
        back(activity)
        awaitText("Agents")
    }

    @Test fun recoveryReadsOnlyTheOriginalBridgeRevisionAndPane() = withApp { server, _ ->
        server.piChat = chatMessage("Before loss")
        click("Pane A")
        awaitText("Before loss")
        server.failSnapshots = true
        awaitText("Pi conversation unavailable")
        compose.onNodeWithText("Before loss").assertDoesNotExist()
        val boundReads = server.chatReadCount
        server.revision = "restarted"
        server.failSnapshots = false
        val snapshots = server.snapshotRequests
        compose.waitUntil(8_000) { server.snapshotRequests >= snapshots + 2 }
        compose.onNodeWithText("Pi conversation unavailable").assertIsDisplayed()
        assertEquals("a changed bridge revision invalidates the target", boundReads, server.chatReadCount)
        assertNoTerminal(server)

        backToAgents()
        server.piChat = chatMessage("After explicit selection").put("instanceId", "new")
        click("Pane A")
        awaitText("After explicit selection")
        assertChatTarget(server.lastChatRead!!, "%1", null)
    }

    @Test fun boundChatRejectsReplacementUntilExplicitSelection() = withApp { server, _ ->
        server.piChat = chatMessage("Original chat")
        click("Pane A")
        awaitText("Original chat")
        server.piChat = chatMessage("Replacement chat").put("instanceId", "another-pi")
        awaitText("Pi conversation unavailable")
        compose.onNodeWithText("Replacement chat").assertDoesNotExist()
        assertChatTarget(server.lastChatRead!!, "%1", "pi")
        assertNoTerminal(server)
        backToAgents()
        click("Pane A")
        awaitText("Replacement chat")
        assertChatTarget(server.lastChatRead!!, "%1", null)
    }

    @Test fun reviewAndStopTrackingRemainAvailableDuringChatOutage() = withApp { server, _ ->
        server.piChat = chat("Original attempt")
        click("Pane A")
        awaitText("Send")
        click("Send")
        val first = server.nextPiSend("Original attempt")
        server.chatStatus = "503 Unavailable"
        first.reply("drop")
        awaitText("Pi conversation unavailable")
        click("Review and resend")
        awaitText("Original attempt")
        awaitText("The current PC draft is unavailable. Wait for it before resending.")
        compose.onNodeWithText("Resend draft").assertDoesNotExist()
        click("Stop tracking")
        compose.onNodeWithText("Send unconfirmed").assertDoesNotExist()
        assertEquals(1, server.piSendCount)
        assertEquals(0, server.piEditCount)
    }

    @Test fun sendUsesFreshBoundReadAndOnlyConfirmsNewCompleteExactUserText() = withApp("true") { server, _ ->
        val prompt = "  Repeat π\nplease  "
        val old = chatUser("previous", prompt)
        server.piChat = chat(prompt, messages = listOf(old))
        click("Pane A")
        awaitText("Send")
        val reads = server.chatReadCount
        click("Send")
        val action = server.nextPiSend(prompt)
        assertTrue(server.chatReadCount > reads)
        assertEquals("pi", server.lastChatRead!!.getString("instanceId"))
        action.reply("204 No Content")
        awaitText("Handed to Pi. Checking chat…")

        server.piChat = chat("", "r2", listOf(old, chatUser("preview", prompt).put("textComplete", false)))
        awaitText("Send unconfirmed")
        compose.onNodeWithText("Seen in chat").assertDoesNotExist()
        assertEquals(1, server.piSendCount)
        server.piChat = chat("", "r2", listOf(old, chatUser("new", prompt)))
        awaitText("Seen in chat")
        assertEquals(1, server.piSendCount)
        server.piChat = chat("", "r3").put("sendEpoch", "b".repeat(32))
        awaitText("No messages to show.")
        compose.onNodeWithText("Seen in chat").assertDoesNotExist()
    }

    @Test fun lostSendRequiresReviewAndNeverOverwritesNewerPcDraft() = withApp("true") { server, activity ->
        val prompt = "Synthetic attempt"
        server.piChat = chat(prompt)
        click("Pane A")
        awaitText("Send")
        click("Send")
        val first = server.nextPiSend(prompt)
        server.piChat = chat("Newer PC draft", "r2")
        first.reply("drop")
        awaitText("Send unconfirmed")
        compose.waitUntil(timeoutMillis = 8_000) { server.chatReadCount >= 3 }
        click("Review and resend")
        awaitText("Attempted text")
        awaitText(prompt)
        awaitText("This prompt may already have reached Pi. Resending may run it twice. Check the conversation before resending.")
        compose.onNodeWithText("Resend draft").assertDoesNotExist()
        assertEquals(0, server.piEditCount)
        assertEquals(1, server.piSendCount)
        click("Back to draft")

        activity.onActivity {
            val field = findDraftEditor(it.window.decorView)!!
            assertEquals("Newer PC draft", field.text.toString())
            field.setText(prompt) // User deliberately re-enters the attempted text.
        }
        val edit = checkNotNull(server.piEdits.poll(7, TimeUnit.SECONDS))
        assertEquals(prompt, edit.body.getString("text"))
        assertEquals(revision("r2"), edit.body.getString("draftRevision"))
        server.piChat = chat(prompt, "r3")
        edit.reply("204 No Content", revision("r3"))
        compose.waitUntil(timeoutMillis = 8_000) { server.chatReadCount >= 4 }
        backToAgents()
        click("Pane A")
        awaitText("Send unconfirmed")
        click("Review and resend")
        compose.onNodeWithText("Resend draft").assertIsEnabled()
        assertEquals(1, server.piSendCount)
        click("Resend draft")
        val retry = server.nextPiSend(prompt)
        assertEquals(revision("r3"), retry.body.getString("draftRevision"))
        server.piChat = chat("", "r4", listOf(chatUser("accepted", prompt)))
        retry.reply("503 Service Unavailable")
        awaitText("Seen in chat")
        assertEquals(2, server.piSendCount)
        assertEquals(1, server.piEditCount)
    }

    @Test fun stopTrackingOnlyClearsPhoneNoticeAndAllowsSendingNewerPcDraft() = withApp("true") { server, activity ->
        server.piChat = chat("First draft")
        click("Pane A")
        awaitText("Send")
        click("Send")
        val first = server.nextPiSend("First draft")
        server.piChat = chat("Different PC draft", "r2")
        first.reply("503 Service Unavailable")
        awaitText("Send unconfirmed")
        click("Review and resend")
        awaitText("Stop tracking only clears this notice. It cannot undo anything in Pi. Sending this prompt later may duplicate it.")
        click("Stop tracking")
        compose.onNodeWithText("Send unconfirmed").assertDoesNotExist()
        assertEquals(0, server.piEditCount)
        assertEquals(1, server.piSendCount)
        compose.onNodeWithText("Send").assertIsEnabled()
        awaitDraft(activity, "Different PC draft")
        click("Send")
        val next = server.nextPiSend("Different PC draft")
        assertEquals(revision("r2"), next.body.getString("draftRevision"))
        next.reply("409 Conflict")
        awaitText("Send rejected. Review the current Pi chat and draft.")
        compose.onNodeWithText("Send unconfirmed").assertDoesNotExist()
        assertEquals(2, server.piSendCount)
    }

    @Test fun freshlyChangedPcDraftRejectsStaleTapBeforeSendPost() = withApp("true") { server, activity ->
        server.piChat = chat("Original PC draft")
        click("Pane A")
        awaitText("Send")
        val old = compose.onNodeWithText("Send").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        activity.onActivity {
            server.piChat = chat("New PC draft", "r2")
            old()
        }
        awaitText("Send not attempted. Review the current PC draft and try again.")
        assertEquals(0, server.piSendCount)
        assertTrue(server.chatReadCount >= 2)
    }

    @Test fun oldSendClickCannotSubmitWhilePhoneDraftIsPending() = withApp("true") { server, activity ->
        server.piChat = chat("Original PC draft")
        click("Pane A")
        awaitText("Send")
        val click = compose.onNodeWithText("Send").fetchSemanticsNode().config[SemanticsActions.OnClick].action!!
        activity.onActivity {
            findDraftEditor(it.window.decorView)!!.setText("Latest phone edit")
            click() // Action still refers to the draft displayed before the IME edit.
        }
        val edit = checkNotNull(server.piEdits.poll(7, TimeUnit.SECONDS))
        assertEquals("Latest phone edit", edit.body.getString("text"))
        compose.onNodeWithText("Send").assertIsNotEnabled()
        server.piChat = chat("Latest phone edit", "r2")
        edit.reply("204 No Content", revision("r2"))
        assertNull(server.piSends.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun absentSendCapabilityReadOnlyAndBusyNeverPostSend() = withApp("true") { server, _ ->
        server.piChat = chat("PC draft").removeField("sendEpoch")
        click("Pane A")
        awaitText("Send on PC")
        compose.onNodeWithText("Send").assertDoesNotExist()
        server.piChat = chat("PC draft").put("inputEnabled", false)
        awaitText("Read-only draft. Send on PC.")
        compose.onNodeWithText("Send").assertDoesNotExist()
        server.piChat = chat("PC draft").put("activity", "working")
        awaitText("Send available when Pi is idle.")
        compose.onNodeWithText("Send").assertIsNotEnabled()
        assertEquals(0, server.piSendCount)
    }

    @Test fun liveDraftKeepsImeCompositionAndUsesFreshBaselineAfterStoppedForeground() = withApp { server, activity ->
        server.piChat = chat("Start")
        click("Pane A")
        awaitText("Send")
        val firstFeed = checkNotNull(server.feeds.poll(5, TimeUnit.SECONDS))
        assertChatTarget(firstFeed, "%1", "pi")
        assertEquals("bridge", firstFeed.getString("bridgeRevision"))
        activity.onActivity {
            val editor = findDraftEditor(it.window.decorView)!!
            assertTrue(editor.requestFocus())
            editor.setSelection(editor.length())
            editor.onCreateInputConnection(EditorInfo())!!.setComposingText(" a", 1)
        }
        val first = checkNotNull(server.piEdits.poll(5, TimeUnit.SECONDS))
        activity.onActivity {
            val editor = findDraftEditor(it.window.decorView)!!
            editor.onCreateInputConnection(EditorInfo())!!.setComposingText(" ab", 1)
            editor.setSelection(6)
        }
        first.reply("204 No Content", revision("r2"))
        server.piChat = chat("Start a", "r2")
        val second = checkNotNull(server.piEdits.poll(5, TimeUnit.SECONDS))
        assertEquals("Start ab", second.body.getString("text"))
        assertEquals(revision("r2"), second.body.getString("draftRevision"))
        activity.onActivity {
            val editor = findDraftEditor(it.window.decorView)!!
            assertEquals("Start ab", editor.text.toString())
            assertTrue(editor.hasFocus())
            assertEquals(6, editor.selectionStart)
            assertTrue(BaseInputConnection.getComposingSpanStart(editor.text as Spannable) >= 0)
        }

        activity.moveToState(Lifecycle.State.CREATED)
        second.reply("409 Conflict")
        server.piChat = chat("Fresh PC", "r3")
        compose.waitUntil(5_000) { server.activeFeeds.get() == 0 }
        activity.moveToState(Lifecycle.State.RESUMED)
        assertChatTarget(checkNotNull(server.feeds.poll(5, TimeUnit.SECONDS)), "%1", "pi")
        awaitText("Review PC draft")
        awaitDraft(activity, "Start ab")
        assertEquals(2, server.piEditCount)
        assertEquals(0, server.piSendCount)
        click("Review PC draft")
        awaitText("Fresh PC")
        click("Keep PC draft")
        awaitDraft(activity, "Fresh PC")
        compose.onNodeWithText("Review PC draft").assertDoesNotExist()
        assertEquals(2, server.piEditCount)
    }

    @Test fun oldBridgeReadsChatButNeverFallsBackToPhoneWrites() = withApp { server, activity ->
        server.legacyDraft = true
        server.piChat = chat("Old draft", messages = listOf(chatUser("old", "Read still works")))
        click("Pane A")
        awaitText("Read still works")
        awaitText("Live draft unavailable. Update the PC bridge and Pi extension.")
        activity.onActivity {
            assertNull(findDraftEditor(it.window.decorView)!!.onCreateInputConnection(EditorInfo()))
        }
        compose.onNodeWithText("Send").assertDoesNotExist()
        assertEquals(0, server.piEditCount)
        assertEquals(0, server.piSendCount)
    }

    private fun awaitDraft(activity: ActivityScenario<MainActivity>, expected: String) {
        compose.waitUntil(5_000) {
            var actual: String? = null
            activity.onActivity { actual = findDraftEditor(it.window.decorView)?.text?.toString() }
            actual == expected
        }
    }

    private fun revision(value: String): String = "%032x".format(value.removePrefix("r").toInt())

    private fun chat(draft: String, revision: String = "r1", messages: List<JSONObject> = emptyList()): JSONObject =
        JSONObject().put("instanceId", "pi").put("draftRevision", revision(revision)).put("draft", draft)
            .put("messages", JSONArray(messages)).put("subagents", JSONObject.NULL).put("activity", "idle")
            .put("queued", false).put("inputEnabled", true).put("sendEpoch", "a".repeat(32))

    private fun chatMessage(text: String) = chat("", messages = listOf(chatUser("message", text)))

    private fun chatUser(id: String, text: String) = JSONObject().put("id", id).put("role", "user").put("text", text)

    private fun JSONObject.removeField(name: String) = apply { remove(name) }

    private fun findDraftEditor(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) findDraftEditor(view.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun withApp(inputCapability: String? = null, block: (PaneServer, ActivityScenario<MainActivity>) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        assertTrue(preferences.edit().clear().commit())
        try {
            PaneServer(inputCapability).use { server ->
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    compose.onNode(hasSetTextAction() and hasText("Hostname or IP address"))
                        .performTextReplacement("127.0.0.1")
                    compose.onNode(hasSetTextAction() and hasText("Port"))
                        .performTextReplacement(server.port.toString())
                    click("Save and connect")
                    awaitText("Pane A")
                    block(server, activity)
                }
            }
        } finally {
            assertTrue(preferences.edit().clear().commit())
        }
    }

    private fun click(text: String) = compose.onNodeWithText(text).performClick()

    private fun backToAgents() = compose.onNodeWithContentDescription("Back to agents").performClick()

    private fun back(activity: ActivityScenario<MainActivity>) = activity.onActivity {
        it.onBackPressedDispatcher.onBackPressed()
    }

    private fun awaitText(text: String, substring: Boolean = false) {
        compose.waitUntil(conditionDescription = "text '$text' is visible", timeoutMillis = 8_000) {
            compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private class Read(val target: JSONObject, val snapshotRequests: Int) {
        val response = LinkedBlockingQueue<JSONObject>(1)
        fun reply(chat: JSONObject) { check(response.offer(chat)) }
    }

    private class Input(val body: JSONObject) {
        val response = LinkedBlockingQueue<Pair<String, String?>>(1)
        fun reply(status: String, revision: String? = null) { check(response.offer(status to revision)) }
    }

    private inner class PaneServer(initialCapability: String?) : AutoCloseable {
        private val inputCapability = initialCapability
        @Volatile var revision = "bridge"
        @Volatile var holdChat = false
        @Volatile var captureCount = 0
        @Volatile var chatStatus: String? = null
        @Volatile var inputCount = 0
        @Volatile var openCount = 0
        @Volatile var piChat: JSONObject? = null
        @Volatile var lastChatRead: JSONObject? = null
        @Volatile var chatReadCount = 0
        @Volatile var piSendCount = 0
        @Volatile var piEditCount = 0
        val piSends = LinkedBlockingQueue<Input>()
        val piEdits = LinkedBlockingQueue<Input>()
        val feeds = LinkedBlockingQueue<JSONObject>()
        val activeFeeds = AtomicInteger()
        @Volatile var legacyDraft = false
        @Volatile var failSnapshots = false
        @Volatile var paneBMode: String? = null
        @Volatile var snapshotRequests = 0
            private set
        val reads = LinkedBlockingQueue<Read>()
        private val listener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = listener.localPort
        private val executor = Executors.newSingleThreadExecutor()
        private val clients = Executors.newCachedThreadPool()
        private val failures = LinkedBlockingQueue<Throwable>()
        private val worker = executor.submit {
            try {
                while (!listener.isClosed) {
                    val client = listener.accept()
                    clients.execute {
                        try { client.use(::serve) }
                        catch (_: IOException) { /* Lifecycle changes cancel requests. */ }
                        catch (failure: Throwable) { failures.add(failure) }
                    }
                }
            } catch (failure: SocketException) {
                if (!listener.isClosed) throw failure
            }
        }

        private fun serve(client: Socket) {

            client.soTimeout = 3000
            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val request = input.readLine() ?: return
            val headers = generateSequence { input.readLine()?.takeUnless(String::isEmpty) }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            var status = if (request.startsWith("GET ") && failSnapshots) "503 Unavailable" else "200 OK"
            fun body(): JSONObject = JSONObject(ByteArray(headers.getValue("content-length").toInt()) {
                input.read().also { check(it >= 0) }.toByte()
            }.toString(Charsets.UTF_8))
            var ack: String? = null
            val (type, text) = when (request) {
                "GET /v1/connection/snapshot HTTP/1.1" -> {
                    snapshotRequests++
                    "application/json" to snapshot()
                }
                "POST /v1/workspace/send-input HTTP/1.1" -> {
                    body()
                    inputCount++
                    status = "204 No Content"
                    "application/json" to ""
                }
                "POST /v1/workspace/open-shell HTTP/1.1" -> {
                    body()
                    openCount++
                    status = "204 No Content"
                    "application/json" to ""
                }
                "POST /v1/workspace/read-pi-chat HTTP/1.1" -> {
                    val target = body()
                    lastChatRead = target
                    chatReadCount++
                    val snapshot = if (holdChat) {
                        val read = Read(target, snapshotRequests)
                        reads.add(read)
                        read.response.poll(2500, TimeUnit.MILLISECONDS)
                    } else piChat
                    status = chatStatus ?: if (snapshot == null) "404 Not Found" else "200 OK"
                    "application/json" to (snapshot?.toString() ?: "")
                }
                "POST /v1/workspace/stream-pi-draft HTTP/1.1" -> {
                    serveDraft(client, body())
                    return
                }
                "POST /v1/workspace/send-pi-draft HTTP/1.1", "POST /v1/workspace/edit-pi-draft HTTP/1.1" -> {
                    assertFalse(headers.containsKey("transfer-encoding"))
                    assertEquals("application/json", headers["content-type"])
                    val action = Input(body())
                    if (request.contains("/send-pi-draft")) {
                        piSendCount++
                        piSends.add(action)
                    } else {
                        piEditCount++
                        piEdits.add(action)
                    }
                    val response = action.response.poll(5, TimeUnit.SECONDS)
                    status = response?.first ?: "503 Fixture timeout"
                    ack = response?.second
                    if (request.contains("/edit-pi-draft")) assertEquals("1", headers["x-glowkin-draft-revision"])
                    if (status == "drop") return
                    "application/json" to ""
                }
                "POST /v1/workspace/read-pane HTTP/1.1" -> {
                    body()
                    captureCount++
                    "text/plain; charset=utf-8" to "TERMINAL_ONLY_MARKER"
                }
                else -> error("Unexpected request: $request")
            }
            val bytes = text.toByteArray()
            client.getOutputStream().apply {
                write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n" +
                    (ack?.let { "X-Glowkin-Draft-Revision: $it\r\n" } ?: "") + "\r\n").toByteArray())
                write(bytes)
            }
        }

        private fun serveDraft(client: Socket, target: JSONObject) {
            feeds.add(target)
            val output = client.getOutputStream()
            if (legacyDraft) {
                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val initial = piChat
            if (initial == null || chatStatus != null || initial.getString("instanceId") != target.getString("instanceId")) {
                output.write("HTTP/1.1 409 Conflict\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            activeFeeds.incrementAndGet()
            try {
                output.write("HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nConnection: close\r\n\r\n".toByteArray())
                var previous: String? = null
                while (!listener.isClosed && !failSnapshots && chatStatus == null && target.getString("bridgeRevision") == revision) {
                    val chat = piChat ?: return
                    if (chat.getString("instanceId") != target.getString("instanceId")) return
                    val text = chat.getString("draft")
                    val editable = chat.getBoolean("inputEnabled") && chat.getString("activity") in listOf("idle", "working")
                    val frame = JSONObject().put("instanceId", chat.getString("instanceId"))
                        .put("draftRevision", chat.getString("draftRevision")).put("editable", editable)
                        .put("sendable", editable && text.isNotBlank() && chat.getString("activity") == "idle" && !chat.getBoolean("queued"))
                    if (previous != text) frame.put("draft", text)
                    previous = text
                    output.write("$frame\n".toByteArray())
                    output.flush()
                    Thread.sleep(30)
                }
            } finally {
                activeFeeds.decrementAndGet()
            }
        }

        fun nextChat(pane: String, instance: String? = null): Read {
            val read = checkNotNull(reads.poll(7, TimeUnit.SECONDS)) { "No chat request for $pane" }
            assertChatTarget(read.target, pane, instance)
            return read
        }

        fun nextPiSend(expectedText: String): Input {
            val action = checkNotNull(piSends.poll(7, TimeUnit.SECONDS)) { "No Pi send request" }
            assertEquals(8, action.body.length())
            assertEquals("%1", action.body.getString("paneId"))
            assertEquals("@1", action.body.getString("windowId"))
            assertEquals("\$0", action.body.getString("sessionId"))
            assertEquals("123-456", action.body.getString("generation"))
            assertEquals("pi", action.body.getString("instanceId"))
            assertEquals("bridge", action.body.getString("bridgeRevision"))
            assertEquals(expectedText, action.body.getString("text"))
            return action
        }

        private fun snapshot(): String {
            val capability = inputCapability?.let { "\"paneInputEnabled\":$it," } ?: ""
            val mode = paneBMode
            val paneBDetails = when (mode) {
                "terminal" -> ""","mode":"terminal","workingDirectory":"$PaneBPath""""
                "pi" -> ""","mode":"pi","piInstanceId":"$PaneBPiInstance""""
                else -> ""
            }
            return """{$capability"protocolVersion":1,"revision":"$revision","terminalInputEnabled":${mode != null},
                "workspace":{"status":"ready","session":{"id":"${'$'}0","name":"work","generation":"123-456","panes":[
                {"windowId":"@1","name":"Pane A","paneId":"%1"},{"windowId":"@2","name":"Pane B","paneId":"%2"$paneBDetails}]}}}"""
        }

        override fun close() {
            listener.close()
            try {
                worker.get(7, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
                clients.shutdown()
                check(clients.awaitTermination(7, TimeUnit.SECONDS))
                failures.peek()?.let { throw AssertionError("Fixture failed", it) }
            }
        }
    }
}

private const val PaneBPath = "/fixtures/pane-b"
private val PaneBPiInstance = "b".repeat(32)
