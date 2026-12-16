package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Paragraph
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text as MarkdownText
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import java.net.URI
import java.net.URISyntaxException

// A subset of Markdown. Unsupported syntax stays literal.
@Composable
internal fun PiChatMarkdown(
    text: String,
    modifier: Modifier,
    proseStyle: TextStyle = MaterialTheme.typography.bodyMedium,
    onCopyCode: ((String) -> Unit)? = null,
) {
    val blocks = remember(text) { markdownBlocks(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Prose -> Text(block.text, style = proseStyle)
                is MarkdownBlock.Heading -> Text(
                    block.text,
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                is MarkdownBlock.Table -> PiChatMarkdownTable(block, proseStyle)
                is MarkdownBlock.Code -> Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        block.language?.let {
                            Text(it, style = MaterialTheme.typography.terminalMetadata,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            text = block.text,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = PlexMono,
                            softWrap = false,
                        )
                        if (onCopyCode != null && block.text.isNotEmpty()) {
                            DisableSelection {
                                TextButton(onClick = { onCopyCode(block.text) }) { Text("Copy code") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PiChatMarkdownTable(table: MarkdownBlock.Table, proseStyle: TextStyle) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val tableWidth = maxOf(maxWidth, 96.dp * table.alignments.size)
        val overflows = tableWidth > maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(
                    Modifier
                        .horizontalScroll(rememberScrollState(), enabled = overflows)
                        .width(tableWidth),
                ) {
                    table.rows.forEachIndexed { index, cells ->
                        val header = index == 0
                        if (!header) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            Modifier.fillMaxWidth().then(
                                if (header) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                else Modifier,
                            ),
                        ) {
                            cells.forEachIndexed { column, cell ->
                                Text(
                                    text = cell,
                                    modifier = Modifier.weight(1f).padding(8.dp)
                                        .then(if (header) Modifier.semantics { heading() } else Modifier),
                                    style = proseStyle,
                                    textAlign = table.alignments[column],
                                    fontWeight = if (header) FontWeight.SemiBold else null,
                                )
                            }
                        }
                    }
                }
            }
            if (overflows) {
                DisableSelection {
                    Text(
                        "Swipe sideways for more columns",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal sealed interface MarkdownBlock {
    data class Prose(val text: AnnotatedString) : MarkdownBlock
    data class Heading(val text: AnnotatedString) : MarkdownBlock
    data class Code(val text: String, val language: String?) : MarkdownBlock
    data class Table(val rows: List<List<AnnotatedString>>, val alignments: List<TextAlign>) : MarkdownBlock
}

private val fenceStart = Regex("""^ {0,3}(`{3,}(?!`)|~{3,}(?!~))\s*(.*)$""")
private val headingLine = Regex("""^ {0,3}#{1,6}\s+(.*)$""")
private val bullet = Regex("""^(\s*)[-+*]\s+""")
private val inlineParser = Parser.builder()
    .enabledBlockTypes(emptySet())
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .build()
private val linkStyles = TextLinkStyles(style = SpanStyle(textDecoration = TextDecoration.Underline))

private val tableParser = Parser.builder()
    .extensions(listOf(TablesExtension.builder().maxCells(2_000).build()))
    .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
    .build()

internal fun markdownBlocks(text: String): List<MarkdownBlock> = buildList {
    val lines = text.lineSequence().iterator()
    val prose = mutableListOf<String>()
    fun addProse(lines: List<String>) {
        if (lines.any { it.isNotBlank() }) add(MarkdownBlock.Prose(proseText(lines)))
    }
    fun flushProse() {
        var start = 0
        for (table in prose.tables()) {
            val spans = table.sourceSpans
            val first = spans.first().lineIndex
            val block = table.toChatTable(prose) ?: continue
            addProse(prose.subList(start, first))
            add(block)
            start = spans.last().lineIndex + 1
        }
        addProse(prose.subList(start, prose.size))
        prose.clear()
    }
    while (lines.hasNext()) {
        val line = lines.next()
        val opening = fenceStart.matchEntire(line)
        val fence = opening?.groupValues?.get(1)
        val info = opening?.groupValues?.get(2).orEmpty()
        if (fence == null || (fence.first() == '`' && '`' in info)) {
            val title = headingLine.matchEntire(line)
            if (title == null) {
                prose.add(line)
            } else {
                flushProse()
                add(MarkdownBlock.Heading(buildAnnotatedString { appendInline(title.groupValues[1]) }))
            }
            continue
        }
        flushProse()
        val language = info.trim().takeWhile { !it.isWhitespace() }.ifEmpty { null }
        val code = mutableListOf<String>()
        while (lines.hasNext()) {
            val codeLine = lines.next()
            val indent = codeLine.indexOfFirst { it != ' ' }
            if (indent in 0..3) {
                val closing = codeLine.substring(indent).trimEnd()
                if (closing.length >= fence.length && closing.all { it == fence.first() }) break
            }
            code.add(codeLine)
        }
        add(MarkdownBlock.Code(code.joinToString("\n"), language))
    }
    flushProse()
}

private fun List<String>.tables(): Sequence<TableBlock> {
    if (none { '|' in it }) return emptySequence()
    val document = try {
        tableParser.parse(joinToString("\n"))
    } catch (_: IllegalArgumentException) {
        // If a table exceeds the cell limit, keep the source readable as prose.
        return emptySequence()
    }
    return document.children().filterIsInstance<TableBlock>()
}

private fun Node.children(): Sequence<Node> = generateSequence(firstChild) { it.next }

private fun TableBlock.toChatTable(lines: List<String>): MarkdownBlock.Table? {
    val rows = children().flatMap { it.children() }.map { row ->
        row.children().filterIsInstance<TableCell>().toList()
    }.toList()
    val header = rows.first()
    val separator = lines[sourceSpans[1].lineIndex].trim().removePrefix("|").removeSuffix("|")
    // CommonMark accepts extra separator columns; GFM requires the same count as the header.
    if (separator.count { it == '|' } + 1 != header.size) return null

    val alignments = header.map { cell ->
        when (cell.alignment) {
            TableCell.Alignment.LEFT -> TextAlign.Left
            TableCell.Alignment.CENTER -> TextAlign.Center
            TableCell.Alignment.RIGHT -> TextAlign.Right
            null -> TextAlign.Start
        }
    }
    val cells = rows.map { row ->
        row.map { cell ->
            val source = cell.sourceSpans.singleOrNull()?.let { span ->
                lines[span.lineIndex].substring(span.columnIndex, span.columnIndex + span.length)
            }.orEmpty()
            buildAnnotatedString { appendInline(source.trim().replace("\\|", "|")) }
        }
    }
    return MarkdownBlock.Table(cells, alignments)
}

private fun proseText(lines: List<String>): AnnotatedString = buildAnnotatedString {
    val first = lines.indexOfFirst { it.isNotBlank() }
    val last = lines.indexOfLast { it.isNotBlank() }
    for (index in first..last) {
        if (index > first) append('\n')
        val line = lines[index]
        val marker = bullet.find(line)
        if (marker != null) {
            append(marker.groupValues[1])
            append("• ")
            appendInline(line.substring(marker.range.last + 1))
        } else {
            appendInline(line)
        }
    }
}

private fun AnnotatedString.Builder.appendInline(text: String) {
    val paragraph = inlineParser.parse(text).firstChild as? Paragraph
    if (paragraph == null) {
        append(text)
        return
    }
    append(text.takeWhile { it == ' ' || it == '\t' })
    appendInlineChildren(paragraph, text)
    append(text.takeLastWhile { it == ' ' || it == '\t' })
}

private fun AnnotatedString.Builder.appendInlineChildren(parent: Node, source: String) {
    fun Node.literalSource(): String = sourceSpans.single().let {
        source.substring(it.columnIndex, it.columnIndex + it.length)
    }
    for (node in parent.children()) {
        when (node) {
            is MarkdownText -> append(node.literal)
            is Code -> withStyle(SpanStyle(fontFamily = PlexMono)) { append(node.literal) }
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInlineChildren(node, source)
            }
            is Emphasis -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlineChildren(node, source)
            }
            is Link -> if (node.destination.isWebLink()) {
                withLink(LinkAnnotation.Url(node.destination, linkStyles)) {
                    appendInlineChildren(node, source)
                }
            } else {
                append(node.literalSource())
            }
            else -> append(node.literalSource())
        }
    }
}

private fun String.isWebLink(): Boolean {
    val uri = try {
        URI(this)
    } catch (_: URISyntaxException) {
        return false
    }
    return (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true)) &&
        !uri.rawAuthority.isNullOrEmpty()
}

@Preview(name = "Markdown · narrow table", widthDp = 320)
@Composable
private fun PiChatNarrowTablePreview() {
    PiChatMarkdownPreview(
        """
        ## Export summary

        | Output | Files |
        | :--- | ---: |
        | **Daily report** | 12 |
        | `archive\|old` | 3 |
        """.trimIndent(),
    )
}

@Preview(name = "Markdown · wide table", widthDp = 320)
@Composable
private fun PiChatWideTablePreview() {
    PiChatMarkdownPreview(
        """
        ## Export jobs

        | Job | Schedule | Status | Files | Notes |
        | :--- | :--- | :---: | ---: | :--- |
        | Daily report | Weekdays at 6:00 | **Ready** | 12 | Includes the current reporting period |
        | Archive | Sunday at 23:00 | Pending | 3 | Checksums run after the export |

        The next run starts tonight.
        """.trimIndent(),
    )
}

@Composable
private fun PiChatMarkdownPreview(text: String) {
    GlowkinTheme {
        Surface {
            PiChatMarkdown(text, Modifier.fillMaxWidth().padding(16.dp), MaterialTheme.typography.bodyLarge)
        }
    }
}
