package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.history

import android.content.res.Configuration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.domain.PiHistoryNode
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.PlexMono

/** Nodes are ordered oldest first among siblings; the newest child continues its parent's lane. */
@Composable
internal fun PiTree(
    nodes: List<PiHistoryNode>,
    currentId: String?,
    onContinue: ((nodeId: String, summarize: Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val rows = remember(nodes, currentId) { treeRows(nodes, currentId) }
    val nodesById = remember(nodes) { nodes.associateBy { it.id } }
    var selectedId by rememberSaveable(currentId) { mutableStateOf(currentId) }
    var continueTargetId by rememberSaveable(currentId) { mutableStateOf<String?>(null) }
    val selectedNode = nodesById[selectedId]
    val maxLane = remember(rows) { rows.maxOfOrNull { it.lane } ?: 0 }

    Scaffold(
        modifier = modifier,
        bottomBar = {
            Button(
                onClick = { continueTargetId = selectedNode?.id },
                enabled = selectedNode != null && selectedNode.id != currentId && onContinue != null,
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)
                    .heightIn(min = 48.dp),
            ) {
                Text("Continue from here")
            }
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (rows.isEmpty()) {
                Text("No session history", Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            } else {
                val laneStep = minOf(36.dp, maxWidth * 0.32f / maxOf(1, maxLane))
                val currentIndex = remember(rows, currentId) { rows.indexOfFirst { it.node.id == currentId } }
                LazyColumn(
                    modifier = Modifier.fillMaxSize().selectableGroup(),
                    state = rememberLazyListState(initialFirstVisibleItemIndex = (currentIndex - 3).coerceAtLeast(0)),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    items(rows, key = { it.node.id }) { row ->
                        PiTreeRow(row, laneStep, row.node.id == selectedId, row.node.id == currentId) {
                            selectedId = row.node.id
                        }
                    }
                }
            }
        }
    }

    nodesById[continueTargetId]?.let { target ->
        var summarize by rememberSaveable(target.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { continueTargetId = null },
            title = { Text("Continue from here?") },
            text = {
                Column {
                    Text(target.displayLabel(), maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text("Files won’t be reverted. Pi may restore the selected user message to the editor.",
                        Modifier.padding(top = 8.dp))
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(summarize, role = Role.Checkbox, onValueChange = { summarize = it }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(summarize, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                        Text("Summarize the branch I’m leaving")
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = onContinue != null && target.id != currentId, onClick = {
                    continueTargetId = null
                    onContinue?.invoke(target.id, summarize)
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { continueTargetId = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PiTreeRow(row: TreeRow, laneStep: Dp, selected: Boolean, current: Boolean, onSelect: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(shape)
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (selected) {
            Box(Modifier.matchParentSize().padding(vertical = 6.dp).background(colors.primaryContainer, shape))
        }
        Canvas(Modifier.matchParentSize()) {
            val centerY = size.height / 2f
            val stroke = 2.dp.toPx()
            val radius = 6.dp.toPx()
            fun x(lane: Int) = (16.dp + laneStep * lane).toPx()
            fun railColor(active: Boolean) = if (active) colors.primary else colors.outline
            fun rail(lane: Int, from: Float, to: Float, active: Boolean) {
                drawLine(railColor(active), Offset(x(lane), from), Offset(x(lane), to), stroke)
            }
            row.incoming.forEach { (lane, active) -> rail(lane, 0f, centerY, active) }
            row.outgoing.forEach { (lane, active) -> rail(lane, centerY, size.height, active) }
            row.branchFrom?.let { parentLane ->
                drawPath(Path().apply {
                    moveTo(x(parentLane), 0f)
                    cubicTo(x(parentLane), centerY * 0.75f, x(row.lane), centerY * 0.15f, x(row.lane), centerY)
                }, railColor(row.onCurrentPath), style = Stroke(stroke))
            }
            val center = Offset(x(row.lane), centerY)
            drawCircle(if (selected) colors.primaryContainer else colors.surface, radius, center)
            drawCircle(railColor(row.onCurrentPath || selected), radius, center, style = Stroke(stroke))
            if (current) drawCircle(colors.primary, 3.dp.toPx(), center)
        }
        Column(Modifier.padding(start = 36.dp + laneStep * row.lane, end = 12.dp, top = 12.dp, bottom = 12.dp)) {
            Text(
                row.node.displayLabel(),
                color = if (selected) colors.onPrimaryContainer else colors.onSurface,
                style = if (selected) MaterialTheme.typography.titleSmall else MaterialTheme.typography.bodyMedium,
                fontFamily = PlexMono,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (current) Text("Current point", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private val treeWhitespace = Regex("\\s+")

private fun PiHistoryNode.displayLabel() = label.replace(treeWhitespace, " ").trim().ifEmpty { "Untitled entry" }

private data class TreeRow(
    val node: PiHistoryNode,
    val lane: Int,
    val branchFrom: Int?,
    val incoming: Map<Int, Boolean>,
    val outgoing: Map<Int, Boolean>,
    val onCurrentPath: Boolean,
)

private fun treeRows(nodes: List<PiHistoryNode>, currentId: String?): List<TreeRow> {
    data class Pending(val node: PiHistoryNode, val lane: Int, val parentLane: Int?, val lastChild: Boolean)

    val byId = nodes.associateBy { it.id }
    val children = nodes.groupBy { it.parentId }
    val path = mutableSetOf<String>()
    var node = byId[currentId]
    while (node != null && path.add(node.id)) node = byId[node.parentId]

    val rails = mutableMapOf<Int, Boolean>()
    val pending = ArrayDeque<Pending>()
    children[null].orEmpty().asReversed().forEach { pending.addLast(Pending(it, 0, null, true)) }
    return buildList {
        while (pending.isNotEmpty()) {
            val (entry, lane, parentLane, lastChild) = pending.removeLast()
            val onCurrentPath = entry.id in path
            val incoming = rails.toMap()
            if (parentLane != null) {
                if (lastChild) rails.remove(parentLane)
                else if (onCurrentPath) rails[parentLane] = false
            }
            val childNodes = children[entry.id].orEmpty()
            for (index in childNodes.indices.reversed()) {
                val last = index == childNodes.lastIndex
                pending.addLast(Pending(childNodes[index], if (last) lane else lane + 1, lane, last))
            }
            if (childNodes.isNotEmpty()) rails[lane] = childNodes.any { it.id in path }
            add(TreeRow(entry, lane, parentLane?.takeIf { !lastChild }, incoming, rails.toMap(), onCurrentPath))
        }
    }
}

@Preview(name = "Pi tree · interactive", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Pi tree · narrow, large text", widthDp = 320, heightDp = 640, fontScale = 1.4f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiTreePreview() {
    var currentId by remember { mutableStateOf("refactor") }
    GlowkinTheme {
        PiTree(previewTreeNodes, currentId, onContinue = { id, _ -> currentId = id })
    }
}

private val previewTreeNodes = listOf(
    PiHistoryNode("start", null, "Start"),
    PiHistoryNode("export", "start", "Prepare export"),
    PiHistoryNode("fix", "export", "Fix edge cases"),
    PiHistoryNode("refactor", "fix", "Refactor options"),
    PiHistoryNode("validation", "refactor", "Add validation"),
    PiHistoryNode("alternative", "validation", "Try alternative\nExplore a separate export pipeline that validates options before reading the worktree."),
    PiHistoryNode("finalize", "refactor", "Finalize"),
)
