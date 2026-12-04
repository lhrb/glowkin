package dev.lhrb.app.glowkin

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata

/** The diff contains unified hunk lines without file headers. */
internal data class WorktreeChangedFile(val path: String, val diffLines: List<String>) {
    val name = path.substringAfterLast('/')
    val directory = path.substringBeforeLast('/', "")
    val additions = diffLines.count { it.startsWith('+') }
    val deletions = diffLines.count { it.startsWith('-') }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PiChanges(
    worktree: String,
    branch: String,
    files: List<WorktreeChangedFile>,
    selectedFile: WorktreeChangedFile?,
    onSelectFile: (WorktreeChangedFile?) -> Unit,
) {
    val fileListState = rememberLazyListState()
    Scaffold(topBar = {
        Column(Modifier.statusBarsPadding()) {
            PrimaryTabRow(selectedTabIndex = 1) {
                Tab(selected = false, onClick = {}, enabled = false, text = { Text("Chat") })
                Tab(selected = true, onClick = { onSelectFile(null) }, text = { Text("Changes · ${files.size}") })
            }
            if (selectedFile != null) {
                TextButton(onClick = { onSelectFile(null) }, modifier = Modifier.padding(start = 4.dp)) {
                    Text("All files")
                }
            }
        }
    }) { padding ->
        val content = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
        if (selectedFile == null) {
            LazyColumn(state = fileListState, modifier = content, contentPadding = PaddingValues(bottom = 16.dp)) {
                item {
                    Column(
                        Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("$worktree worktree", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Branch · $branch",
                            style = MaterialTheme.typography.terminalMetadata,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (files.isEmpty()) {
                    item {
                        Text("No changed files", Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                items(files, key = { it.path }) { file ->
                    ListItem(
                        modifier = Modifier.clickable(onClickLabel = "View diff") { onSelectFile(file) },
                        headlineContent = { Text(file.name, fontFamily = PlexMono) },
                        supportingContent = if (file.directory.isEmpty()) null else {
                            { Text(file.directory, style = MaterialTheme.typography.terminalMetadata) }
                        },
                        trailingContent = { ChangeCounts(file) },
                    )
                }
            }
        } else {
            FileDiff(selectedFile, content)
        }
    }
}

@Composable
private fun ChangeCounts(file: WorktreeChangedFile) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val style = MaterialTheme.typography.terminalMetadata
        Text("+${file.additions}", style = style, color = MaterialTheme.colorScheme.primary)
        Text("−${file.deletions}", style = style, color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun FileDiff(file: WorktreeChangedFile, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(file.name, style = MaterialTheme.typography.titleMedium, fontFamily = PlexMono)
                if (file.directory.isNotEmpty()) {
                    Text(file.directory, style = MaterialTheme.typography.terminalMetadata, color = colors.onSurfaceVariant)
                }
                ChangeCounts(file)
            }
        }
        items(file.diffLines) { line ->
            val (background, foreground) = when {
                line.startsWith('+') -> colors.primaryContainer to colors.onPrimaryContainer
                line.startsWith('-') -> colors.errorContainer to colors.onErrorContainer
                line.startsWith("@@") -> colors.surfaceContainerHigh to colors.onSurfaceVariant
                else -> colors.surfaceContainerLow to colors.onSurface
            }
            Text(
                line,
                Modifier.fillMaxWidth().background(background).padding(horizontal = 16.dp, vertical = 2.dp),
                color = foreground,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = PlexMono,
            )
        }
    }
}

@Preview(name = "Changes · file list (interactive)", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Changes · file list, narrow, large text", widthDp = 320, heightDp = 640, fontScale = 1.4f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiChangesListPreview() = PiChangesPreview()

@Preview(name = "Changes · file diff", widthDp = 390, heightDp = 740, uiMode = Configuration.UI_MODE_NIGHT_NO)
@Preview(name = "Changes · file diff, narrow, large text", widthDp = 320, heightDp = 640, fontScale = 1.4f, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PiChangesDiffPreview() = PiChangesPreview(previewFiles.first())

@Composable
private fun PiChangesPreview(initialFile: WorktreeChangedFile? = null) {
    var selectedFile by remember { mutableStateOf(initialFile) }
    GlowkinTheme {
        PiChanges("field-notes", "feature/csv-export", previewFiles, selectedFile) { selectedFile = it }
    }
}

private val previewFiles = listOf(
    WorktreeChangedFile("src/export/ExportOptions.kt", listOf(
        "@@ -8,4 +8,6 @@",
        " data class ExportOptions(",
        "-    val format: Format = Format.Json,",
        "+    val format: Format = Format.Csv,",
        "     val includeArchived: Boolean = false,",
        "+    val includeHeaders: Boolean = true,",
        "+    val delimiter: Char = ',',",
        " )",
    )),
    WorktreeChangedFile("src/test/export/CsvExportTest.kt", listOf(
        "@@ -24,3 +24,4 @@",
        "     val csv = export(notes)",
        "+    assertTrue(csv.startsWith(\"title,date\"))",
        "     assertTrue(csv.contains(\"Trail notes\"))",
        " }",
    )),
    WorktreeChangedFile("README.md", listOf(
        "@@ -12,3 +12,3 @@",
        " ## Export notes",
        "-Notes are exported as JSON.",
        "+Notes are exported as CSV by default.",
        " Archived notes are excluded.",
    )),
)
