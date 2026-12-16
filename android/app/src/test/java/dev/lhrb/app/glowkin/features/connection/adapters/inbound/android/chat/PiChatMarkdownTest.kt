package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PiChatMarkdownTest {
    @Test fun rendersLabelsAndAnnotatesOnlyTheLinkedText() {
        val text = prose("Read **[the *guide*](https://example.com/a(b) \"Docs\")** or <http://example.org>.")

        assertEquals("Read the guide or http://example.org.", text.text)
        assertEquals(
            listOf("the guide" to "https://example.com/a(b)", "http://example.org" to "http://example.org"),
            text.webLinks(),
        )
    }

    @Test fun rendersLinksInHeadingsAndTableCells() {
        val (heading, table) = markdownBlocks(
            """
            ## [Guide](https://example.com)

            | Docs |
            | --- |
            | [Help](https://example.com/help) |
            """.trimIndent(),
        )

        assertEquals(listOf("Guide" to "https://example.com"), (heading as MarkdownBlock.Heading).text.webLinks())
        assertEquals(
            listOf("Help" to "https://example.com/help"),
            (table as MarkdownBlock.Table).rows[1][0].webLinks(),
        )
    }

    @Test fun leavesNonWebLinksAndCodeLiteralAndUntappable() {
        val unsupported = "[app](intent://example.com) [file](file:///tmp/file) [relative](/help) " +
            "[script](javascript:alert(1)) [malformed](https:/example.com) ![image](https://example.com)"
        val example = "[example](https://example.com)"
        val (prose, code) = markdownBlocks("$unsupported `$example`\n\n```md\n$example\n```")
        val text = (prose as MarkdownBlock.Prose).text

        assertEquals("$unsupported $example", text.text)
        assertTrue(text.webLinks().isEmpty())
        assertEquals(example, (code as MarkdownBlock.Code).text)
    }

    private fun prose(source: String) = (markdownBlocks(source).single() as MarkdownBlock.Prose).text

    private fun AnnotatedString.webLinks(): List<Pair<String, String>> = getLinkAnnotations(0, length).map {
        text.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url
    }
}
