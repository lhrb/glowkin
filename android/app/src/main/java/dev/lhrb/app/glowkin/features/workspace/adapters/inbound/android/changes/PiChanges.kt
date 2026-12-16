package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.changes

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiPaneTab
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.PiPaneTabs
import dev.lhrb.app.glowkin.ui.theme.GlowkinTheme
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata

private data class WorktreeChangedFile(val path: String, val diffLines: List<String>) {
    val name = path.substringAfterLast('/')
    val directory = path.substringBeforeLast('/', "")
    private val hunks = diffLines.asSequence().dropWhile { !it.startsWith("@@") }
    val additions = hunks.count { it.startsWith('+') }
    val deletions = hunks.count { it.startsWith('-') }
}

@Composable
internal fun ChangesContent(
    state: ChangesUiState,
    selectedPath: String?,
    onSelectFile: (String?) -> Unit,
    onSelectPaths: (Set<String>) -> Unit,
    onMessage: (String) -> Unit,
    onRefresh: () -> Unit,
    onCommit: () -> Unit,
    modifier: Modifier,
) {
    val files = remember(state.snapshot) { state.files.map { WorktreeChangedFile(it.path, it.diffLines) } }
    PiChanges(
        worktree = state.snapshot?.worktree,
        branch = state.snapshot?.branch,
        files = files,
        selectedFile = files.firstOrNull { it.path == selectedPath },
        onSelectFile = { onSelectFile(it?.path) },
        selectedPaths = state.checkedPaths,
        onSelectPaths = onSelectPaths,
        message = state.message,
        onMessage = onMessage.takeIf { state.canEditMessage },
        onRefresh = onRefresh.takeIf { state.canRefresh },
        onCommit = onCommit.takeIf { state.canCommit },
        modifier = modifier,
        status = state.status ?: state.readError,
        commitNotice = state.commitOutcome,
        busy = state.loading,
    )
}

@Composable
private fun PiChanges(
    worktree: String?,
    branch: String?,
    files: List<WorktreeChangedFile>,
    selectedFile: WorktreeChangedFile?,
    onSelectFile: (WorktreeChangedFile?) -> Unit,
    selectedPaths: Set<String>,
    onSelectPaths: (Set<String>) -> Unit,
    message: String,
    onMessage: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onRefresh: (() -> Unit)? = null,
    onCommit: (() -> Unit)? = null,
    status: String? = null,
    commitNotice: String? = null,
    busy: Boolean = false,
) {
    val fileListState = rememberLazyListState()
    val checkedCount = files.count { it.path in selectedPaths }
    Scaffold(modifier = modifier, topBar = {
            if (selectedFile != null) {
                TextButton(onClick = { onSelectFile(null) }, modifier = Modifier.padding(start = 4.dp)) {
                    Text("All files")
                }
            }
    }, bottomBar = {
        if (selectedFile == null && (files.isNotEmpty() || message.isNotEmpty())) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    HorizontalDivider()
                    Column(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = message,
                            onValueChange = { onMessage?.invoke(it) },
                            enabled = onMessage != null,
                            label = { Text("Commit message") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
                        Button(onClick = { onCommit?.invoke() }, enabled = onCommit != null, modifier = Modifier.fillMaxWidth()) {
                            Text(when (checkedCount) {
                                0 -> "Commit"
                                1 -> "Commit 1 file"
                                else -> "Commit $checkedCount files"
                            })
                        }
                    }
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
                        if (worktree != null) {
                            Text("$worktree worktree", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Branch · $branch",
                                style = MaterialTheme.typography.terminalMetadata,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (commitNotice != null || status != null) {
                            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                commitNotice?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                                status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (worktree != null && files.isEmpty()) Text("No changed files", style = MaterialTheme.typography.bodyMedium)
                        if (onRefresh != null) TextButton(onClick = onRefresh) { Text("Refresh") }
                    }
                }
                if (files.isNotEmpty()) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            TriStateCheckbox(
                                state = when (checkedCount) {
                                    0 -> ToggleableState.Off
                                    files.size -> ToggleableState.On
                                    else -> ToggleableState.Indeterminate
                                },
                                onClick = {
                                    onSelectPaths(if (checkedCount == files.size) emptySet() else files.map { it.path }.toSet())
                                },
                                modifier = Modifier.semantics { contentDescription = "Select all changed files" },
                            )
                            Text("Changed files (${files.size})", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            ChangeCounts(files.sumOf { it.additions }, files.sumOf { it.deletions })
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                    items(files, key = { it.path }) { file ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = file.path in selectedPaths,
                                onCheckedChange = { checked ->
                                    onSelectPaths(if (checked) selectedPaths + file.path else selectedPaths - file.path)
                                },
                                modifier = Modifier.semantics { contentDescription = "Select ${file.path}" },
                            )
                            Row(
                                Modifier.weight(1f).heightIn(min = 56.dp)
                                    .clickable(onClickLabel = "View diff") { onSelectFile(file) }
                                    .padding(start = 4.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(file.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        file.directory.ifEmpty { "." },
                                        style = MaterialTheme.typography.terminalMetadata,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                ChangeCounts(file.additions, file.deletions)
                                Text(
                                    "›",
                                    Modifier.clearAndSetSemantics {},
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        } else {
            FileDiff(selectedFile, content)
        }
    }
}

@Composable
private fun ChangeCounts(additions: Int, deletions: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val style = MaterialTheme.typography.terminalMetadata
        Text("+$additions", style = style, color = MaterialTheme.colorScheme.primary)
        Text("−$deletions", style = style, color = MaterialTheme.colorScheme.error)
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
                ChangeCounts(file.additions, file.deletions)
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
        var selectedPaths by remember { mutableStateOf(previewFiles.map { it.path }.toSet()) }
        var message by remember { mutableStateOf("") }
        Column(Modifier.statusBarsPadding().imePadding()) {
            PiPaneTabs(PiPaneTab.CHANGES, previewFiles.size, onSelect = { selectedFile = null })
            PiChanges("field-notes", "feature/csv-export", previewFiles, selectedFile, { selectedFile = it },
                selectedPaths, { selectedPaths = it }, message, { message = it }, Modifier.weight(1f))
        }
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
