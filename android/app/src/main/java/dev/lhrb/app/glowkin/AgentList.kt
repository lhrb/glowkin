package dev.lhrb.app.glowkin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.CloseWindowTarget
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.PaneActivity
import dev.lhrb.app.glowkin.features.connection.domain.PaneTarget
import dev.lhrb.app.glowkin.features.connection.domain.WindowMode
import dev.lhrb.app.glowkin.features.connection.domain.Workspace
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceWindow
import dev.lhrb.app.glowkin.ui.theme.Phosphor
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentListHeader(onConnection: () -> Unit) {
    var settingsOpen by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_glowkin_mark), null, Modifier.size(24.dp), tint = Phosphor)
                Column {
                    Text("Glowkin", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Workspace", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        actions = {
            Box {
                IconButton(onClick = { settingsOpen = true }) {
                    Icon(painterResource(R.drawable.ic_settings), contentDescription = "Settings")
                }
                DropdownMenu(expanded = settingsOpen, onDismissRequest = { settingsOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Connection") },
                        onClick = {
                            settingsOpen = false
                            onConnection()
                        },
                    )
                    Text(
                        text = "Version ${BuildConfig.VERSION_NAME}",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.terminalMetadata,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@Composable
internal fun AgentList(
    state: ConnectionState,
    mutating: Boolean,
    actionError: String?,
    listState: LazyListState,
    onRefresh: () -> Unit,
    onSelectPane: (WorkspaceWindow, PaneTarget) -> Unit,
    onStartAgent: (WorkspaceWindow) -> Unit,
    modifier: Modifier = Modifier,
    onCloseWindow: ((CloseWindowTarget, String) -> Unit)? = null,
) {
    val workspace = state.snapshot?.workspace as? Workspace.Ready
    val windows = workspace?.windows.orEmpty()
    val sections = remember(windows) { windowSections(windows) }
    // A malformed snapshot can repeat IDs. Keep every standalone row with positional keys in that case.
    val rowKey: ((WorkspaceWindow) -> String)? = remember(windows) {
        if (windows.distinctBy { it.id }.size == windows.size) ({ "window:${it.id}" }) else null
    }
    var revealed by remember { mutableStateOf<CloseWindowTarget?>(null) }
    val windowRow: @Composable (WorkspaceWindow) -> Unit = { window ->
        val close = state.closeWindowTarget(window)?.takeIf { !mutating && onCloseWindow != null }
        val isRevealed = close != null && revealed == close
        SwipeCloseRow(
            revealed = isRevealed,
            onReveal = close?.let { target -> { show -> revealed = if (show) target else null } },
            onClose = close?.let { target -> { revealed = null; onCloseWindow?.invoke(target, window.name) } },
        ) { closeAction ->
            AgentWindowRow(window, state, { selected, target ->
                revealed = null
                onSelectPane(selected, target)
            }, isRevealed, closeAction)
        }
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
    ) {
        item { AgentListNotice(state, mutating, actionError, onRefresh) }
        for (section in sections) {
            val label = section.heading
            if (section.terminal || label == null) {
                if (section.terminal) {
                    item(key = section.key) {
                        Text(
                            TerminalsHeading,
                            Modifier.padding(start = 12.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
                items(section.windows, key = rowKey) { window -> windowRow(window) }
            } else {
                item(key = section.key) {
                    // Folder keys are snapshot-local. Anchor disclosure to the session and group's first window.
                    key(state.snapshot?.revision, workspace?.target, section.windows.first().id) {
                        FolderCard(label, section.windows, state, windowRow, onStartAgent, mutating)
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentListNotice(state: ConnectionState, mutating: Boolean, actionError: String?, onRefresh: () -> Unit) {
    val workspace = state.snapshot?.workspace
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (state.stale) Text(
                "Stale snapshot — not current PC state",
                style = MaterialTheme.typography.terminalMetadata,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.uncertainMessage?.let { Text(it) }
            when (state.startAgentOutcome) {
                ChangeOutcome.APPLIED -> Text("New agent window accepted by tmux.")
                ChangeOutcome.TARGET_UNAVAILABLE -> Text("Could not start an agent. Check the project window and Pi on the PC.")
                ChangeOutcome.REJECTED -> Text("The PC bridge rejected the launch. Check that starting agents is enabled.")
                ChangeOutcome.UNCERTAIN -> Text(if (state.needsReconciliation) {
                    "Launch not confirmed. Wait for a fresh window list and check the PC before trying again."
                } else {
                    "Launch not confirmed. Check the window list and the PC before trying again."
                })
                else -> Unit
            }
            val guidance = when (workspace) {
                is Workspace.Ready -> when {
                    workspace.windows.isEmpty() -> "No tmux windows reported. Start Pi in a window on the PC."
                    workspace.windows.all { it.mode == WindowMode.TERMINAL } -> null
                    else -> "Choose a tmux window to check for Pi chat."
                }
                Workspace.NoSession -> "Start a tmux session on the PC and run Pi in a window."
                Workspace.MultipleSessions -> "Glowkin supports one tmux session at a time. Manage sessions on the PC."
                Workspace.Unavailable -> "Cannot read tmux. Check that tmux and a session are running on the PC."
                null -> if (state.snapshot == null) {
                    "No window list. Open Settings → Connection to reconnect."
                } else {
                    "This bridge does not report tmux windows. Update the PC bridge to open Pi chat."
                }
            }
            if (guidance != null) Text(guidance, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (workspace != null) TextButton(onClick = onRefresh, enabled = !mutating) { Text("Refresh") }
    }
}

@Composable
private fun FolderCard(
    label: String,
    windows: List<WorkspaceWindow>,
    state: ConnectionState,
    windowRow: @Composable (WorkspaceWindow) -> Unit,
    onStartAgent: (WorkspaceWindow) -> Unit,
    mutating: Boolean,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    val isProject = windows.first().folder != null
    OutlinedCard(
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded }
                .semantics {
                    heading()
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isProject) {
                Icon(painterResource(R.drawable.ic_agent_folder), null, tint = MaterialTheme.colorScheme.primary)
            }
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleLarge.copy(fontFamily = PlexMono))
                Text(
                    if (windows.size == 1) "1 window" else "${windows.size} windows",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val rotation = when {
                expanded -> 0f
                LocalLayoutDirection.current == LayoutDirection.Ltr -> -90f
                else -> 90f
            }
            Icon(painterResource(R.drawable.ic_agent_disclosure), null, Modifier.rotate(rotation))
        }
        if (expanded) {
            for (window in windows) {
                HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
                windowRow(window)
            }
        }
        if (expanded && isProject && state.snapshot?.startAgentEnabled == true) {
            HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
            val anchor = windows.firstOrNull { state.startAgentTarget(it) != null }
            val enabled = !mutating && anchor != null
            Box(
                Modifier.fillMaxWidth()
                    .clickable(enabled = enabled, role = Role.Button) { anchor?.let(onStartAgent) }
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    "+ new agent",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwipeCloseRow(
    revealed: Boolean,
    onReveal: ((Boolean) -> Unit)?,
    onClose: (() -> Unit)?,
    content: @Composable (CustomAccessibilityAction?) -> Unit,
) {
    var travel by remember { mutableFloatStateOf(0f) }
    val threshold = with(LocalDensity.current) { 40.dp.toPx() }
    val dragState = rememberDraggableState { travel += it }
    Row(
        Modifier.fillMaxWidth().draggable(
            dragState, Orientation.Horizontal, enabled = onReveal != null,
            reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
            onDragStarted = { travel = 0f },
            onDragStopped = {
                if (travel <= -threshold) onReveal?.invoke(true)
                if (travel >= threshold) onReveal?.invoke(false)
            },
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            content(onClose?.takeUnless { revealed }?.let { CustomAccessibilityAction("Close window…") { it(); true } })
        }
        AnimatedVisibility(visible = revealed, enter = expandHorizontally(), exit = shrinkHorizontally()) {
            TextButton(
                onClick = { if (revealed) onClose?.invoke() },
                enabled = revealed && onClose != null,
                modifier = Modifier.heightIn(min = 48.dp).padding(end = 4.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = null, modifier = Modifier.size(18.dp))
                Text("Close window…", modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

@Composable
private fun AgentWindowRow(
    window: WorkspaceWindow,
    state: ConnectionState,
    onSelectPane: (WorkspaceWindow, PaneTarget) -> Unit,
    closeRevealed: Boolean,
    closeAction: CustomAccessibilityAction?,
) {
    val terminal = window.mode == WindowMode.TERMINAL
    val target = if (terminal) state.paneTarget(window) else state.chatTarget(window)
    val unread = window.unread && !state.stale
    val topic = window.topic.takeUnless { state.stale }
    val activity = window.activity.takeIf { target != null }
    val status = when (activity) {
        PaneActivity.BUSY -> "Working"
        PaneActivity.IDLE -> "Idle"
        PaneActivity.DONE -> "Done"
        PaneActivity.NEEDS_INPUT -> "Needs input"
        PaneActivity.PERMISSION -> "Permission"
        null -> when {
            state.stale -> "Stale"
            target != null && window.mode == WindowMode.PI -> "Pi chat"
            target != null && !terminal -> "Can check"
            target != null -> null
            window.paneId == null -> "No target"
            else -> "Unavailable"
        }
    }
    val statusColor = if (target != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val stackStatus = closeRevealed || LocalDensity.current.fontScale > 1.2f
    val openLabel = when (window.mode) {
        WindowMode.TERMINAL -> "Open terminal"
        WindowMode.PI -> "Open Pi chat"
        WindowMode.UNKNOWN -> "Check for Pi chat"
    }
    val action = if (target == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = openLabel) {
        onSelectPane(window, target)
    }
    val rowSemantics = Modifier.semantics(mergeDescendants = true) {
        if (unread) stateDescription = "Unread"
        if (closeAction != null) customActions = listOf(closeAction)
    }
    Column(
        Modifier.fillMaxWidth().then(action).then(rowSemantics)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_agent_window), null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            if (unread) Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
            Text(window.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (!stackStatus && status != null) AgentWindowStatus(status, activity, statusColor, Modifier.width(104.dp))
        }
        if (topic != null) {
            Text(
                topic,
                Modifier.padding(start = if (unread) 42.dp else 26.dp, top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (stackStatus && status != null) AgentWindowStatus(status, activity, statusColor, Modifier.padding(start = 26.dp, top = 4.dp))
        if (terminal) {
            window.folder?.let {
                Text(
                    it.name,
                    Modifier.padding(start = 26.dp, top = 4.dp),
                    style = MaterialTheme.typography.terminalMetadata,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (window.paneId == null) {
            Text(
                "No eligible pane. Run Pi in a single-pane window.",
                Modifier.padding(start = 26.dp, top = 4.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AgentWindowStatus(
    status: String,
    activity: PaneActivity?,
    color: Color,
    modifier: Modifier,
) {
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (activity == PaneActivity.BUSY) {
            CircularProgressIndicator(Modifier.size(12.dp), color = color, strokeWidth = 2.dp)
        } else if (activity == null) {
            Box(Modifier.size(7.dp).background(color, CircleShape))
        }
        Text(status, style = MaterialTheme.typography.terminalMetadata, color = color)
    }
}

private const val TerminalsHeading = "Terminals"

internal data class WindowSection(
    val heading: String?,
    val windows: List<WorkspaceWindow>,
    val terminal: Boolean = false,
) {
    val key: String? get() = if (terminal) "terminals" else heading?.let { "group:$it" }
}

internal fun windowSections(windows: List<WorkspaceWindow>): List<WindowSection> {
    val (terminals, candidates) = windows.partition { it.mode == WindowMode.TERMINAL }
    val grouped = candidates.groupBy { it.folder?.key }.toMutableMap()
    val ungrouped = grouped.remove(null).orEmpty()
    // Folder keys belong to this snapshot, so order project groups and suffixes by first appearance.
    val folders = grouped.values.map { it.first().folder!!.name to it }
    val nameCounts = folders.groupingBy { it.first }.eachCount()
    val ungroupedLabel = "Ungrouped".takeIf { ungrouped.isNotEmpty() && folders.isNotEmpty() }
    val reserved = setOfNotNull(ungroupedLabel, TerminalsHeading.takeIf { terminals.isNotEmpty() })
    val usedLabels = (nameCounts.keys + reserved).toMutableSet()
    val nextSuffix = mutableMapOf<String, Int>()
    return buildList {
        for ((name, rows) in folders) {
            var label = name
            if (nameCounts.getValue(name) > 1 || name in reserved) {
                var suffix = nextSuffix.getOrDefault(name, 1)
                do { label = "$name (${suffix++})" } while (!usedLabels.add(label))
                nextSuffix[name] = suffix
            }
            add(WindowSection(label, rows))
        }
        if (ungrouped.isNotEmpty()) add(WindowSection(ungroupedLabel, ungrouped))
        if (terminals.isNotEmpty()) add(WindowSection(TerminalsHeading, terminals, terminal = true))
    }
}
