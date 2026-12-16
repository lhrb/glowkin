package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PiToolResultTest {
    @get:Rule val compose = createComposeRule()

    @Test fun collapsedResultsShowShortTextAndEllipsizeLongOutput() {
        show(listOf(tool("short", "Finished in 1 second"), tool("long", longOutput)))

        compose.onNodeWithText("Finished in 1 second").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Output line 1", substring = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("preview must use at most three lines", layout.lineCount in 1..3)
        assertTrue("preview must show an ellipsis", layout.isLineEllipsized(layout.lineCount - 1))
    }

    @Test fun longPressDeepInResultKeepsItInViewAndDoesNotFollowNewMessages() {
        val messages = mutableStateOf(
            listOf(tool("long", longOutput)) + (1..20).map { reply("newer $it") },
        )
        show { messages.value }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(0)
        compose.onNodeWithText("Expand").performClick()
        val viewportHeight = list.fetchSemanticsNode().boundsInRoot.height
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, viewportHeight * 2) }
        compose.onNodeWithText("Tool result: long").assertIsNotDisplayed()
        compose.onNodeWithText(longOutput).assertIsDisplayed()
        list.performTouchInput { longClick(center) }

        compose.onNodeWithText("Tool result: long").assertIsDisplayed()
        compose.onNodeWithText("Expand").assertIsDisplayed()
        compose.onNodeWithText("newer 20").assertIsNotDisplayed()
        compose.runOnIdle { messages.value += reply("live update") }
        compose.onNodeWithText("Expand").assertIsDisplayed()
        compose.onNodeWithText("live update").assertIsNotDisplayed()
    }

    @Test fun explicitControlAndHorizontalCodeDragStillWork() {
        val line = "code_".repeat(80)
        show(listOf(tool("code", "# Heading\n\n```text\n$line\n```")))

        compose.onNodeWithText("Expand").performClick()
        compose.onNodeWithText("Heading").assertIsDisplayed()
        val code = compose.onNodeWithText(line, useUnmergedTree = true)
        fun codeOffset() = code.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value()
        val offsetBefore = codeOffset()
        code.performTouchInput { swipeLeft() }
        assertTrue("the code should move horizontally", codeOffset() > offsetBefore)
        compose.onNodeWithText("Collapse").assertIsDisplayed().performClick()
        compose.onNodeWithText("Expand").assertIsDisplayed()
        code.assertDoesNotExist()
        compose.onNodeWithText("Expand").performClick()
        code.performTouchInput { longClick() }
        compose.onNodeWithText("Expand").assertIsDisplayed()
        code.assertDoesNotExist()
    }

    @Test fun newMessagesStillFollowAtTheEnd() {
        val messages = mutableStateOf((1..20).map { reply("message $it") })
        show { messages.value }
        compose.onNodeWithText("message 20").assertIsDisplayed()
        compose.runOnIdle { messages.value += reply("live at end") }
        compose.onNodeWithText("live at end").assertIsDisplayed()
    }

    private fun show(messages: List<PiChatMessage>) = show { messages }

    private fun show(messages: () -> List<PiChatMessage>) = compose.setContent {
        GlowkinTheme(dynamicColor = false) {
            Surface {
                PiChatDetail(messages(), null, null, false, null, false, { _, _ -> }, Modifier.fillMaxSize())
            }
        }
    }

    private fun tool(name: String, text: String) = PiChatMessage(name, PiChatRole.TOOL, text, name)

    private fun reply(text: String) = PiChatMessage(text, PiChatRole.ASSISTANT, text)

    private val longOutput = (1..130).joinToString("\n") { "Output line $it" }
}
