package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.agents

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFrom
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.lhrb.app.glowkin.BuildConfig
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.ClosePaneConfirmation
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.ClosePaneDialog
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.ClosePaneNotice
import dev.lhrb.app.glowkin.R
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneImpact
import dev.lhrb.app.glowkin.features.workspace.domain.ClosePaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.WorkspaceState
import dev.lhrb.app.glowkin.features.workspace.domain.PaneActivity
import dev.lhrb.app.glowkin.features.workspace.domain.PaneTarget
import dev.lhrb.app.glowkin.features.workspace.domain.PaneMode
import dev.lhrb.app.glowkin.features.workspace.domain.Workspace
import dev.lhrb.app.glowkin.features.workspace.domain.WorkspacePane
import dev.lhrb.app.glowkin.features.workspace.domain.closePaneTarget
import dev.lhrb.app.glowkin.ui.theme.PlexMono
import dev.lhrb.app.glowkin.ui.theme.agentBodyColor
import dev.lhrb.app.glowkin.ui.theme.terminalMetadata
import dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android.uncertainMessage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentListHeader(onConnection: () -> Unit) {
    var settingsOpen by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_glowkin_mark), null, Modifier.size(32.dp), tint = Color.Unspecified)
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

internal enum class AgentListTab(val label: String) { AGENTS("Agents"), TERMINALS("Terminals") }

@Composable
internal fun AgentListScreen(
    viewModel: AgentListViewModel,
    isActive: () -> Boolean,
    onPaneOpened: (PaneTarget) -> Unit,
    modifier: Modifier = Modifier,
    onOpenProject: (() -> Unit)? = null,
    onResumeSavedChat: (() -> Unit)? = null,
) {
    val shown by viewModel.uiState.collectAsStateWithLifecycle()
    // Capture the same value that renders this list for target validation.
    val state = shown
    AgentList(
        uiState = state,
        listState = rememberLazyListState(),
        onRefresh = viewModel::retry,
        onSelectPane = { target ->
            if (isActive() && viewModel.selectPane(state, target)) onPaneOpened(target)
        },
        onStartAgent = { anchor -> if (isActive()) viewModel.startAgent(state, anchor) },
        modifier = modifier,
        onOpenProject = onOpenProject,
        onResumeSavedChat = onResumeSavedChat,
        onClosePane = { target -> if (isActive()) viewModel.closePane(target) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentList(
    uiState: AgentListUiState,
    listState: LazyListState,
    onRefresh: () -> Unit,
    onSelectPane: (PaneTarget) -> Unit,
    onStartAgent: (WorkspacePane) -> Unit,
    modifier: Modifier = Modifier,
    initialTab: AgentListTab = AgentListTab.AGENTS,
    onOpenProject: (() -> Unit)? = null,
    onClosePane: ((ClosePaneTarget) -> Unit)? = null,
    onResumeSavedChat: (() -> Unit)? = null,
) {
    val state = uiState.connection
    val mutating = uiState.mutating
    var tab by rememberSaveable { mutableStateOf(initialTab) }
    val terminalListState = rememberLazyListState()
    val workspace = state.snapshot?.workspace as? Workspace.Ready
    val panes = workspace?.panes.orEmpty()
    val sections = remember(panes) { paneSections(panes) }
    // Keep malformed duplicate rows visible, but their targets cannot be opened.
    val rowKey: ((WorkspacePane) -> String)? = remember(panes) {
        if (panes.distinctBy { it.rowKey }.size == panes.size) ({ it.rowKey }) else null
    }
    var confirmation by remember { mutableStateOf<ClosePaneConfirmation?>(null) }
    var revealed by remember(tab, mutating, state.stale, state.needsReconciliation) {
        mutableStateOf<ClosePaneTarget?>(null)
    }
    val paneRow: @Composable (WorkspacePane) -> Unit = { pane ->
        val closeTarget = state.closePaneTarget(pane)?.takeIf {
            onClosePane != null && !mutating && it.impact != ClosePaneImpact.FINAL_PANE
        }
        SwipeCloseRow(
            revealed = closeTarget != null && revealed == closeTarget,
            onReveal = closeTarget?.let { target -> { show -> revealed = if (show) target else null } },
            onClose = closeTarget?.let { target ->
                {
                    revealed = null
                    confirmation = ClosePaneConfirmation(target, pane.displayName)
                }
            },
        ) { closeAction ->
            AgentPaneRow(pane, state, { target ->
                revealed = null
                onSelectPane(target)
            }, closeAction)
        }
    }
    confirmation?.let { shown ->
        ClosePaneDialog(shown, mutating || state.stale || state.needsReconciliation,
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                onClosePane?.invoke(shown.target)
            },
        )
    }
    val showTerminals = tab == AgentListTab.TERMINALS
    val visibleSections = sections.filter { it.terminal == showTerminals }
    Column(modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = tab.ordinal) {
            for (option in AgentListTab.entries) {
                Tab(selected = tab == option, onClick = { tab = option }, text = { Text(option.label) })
            }
        }
        LazyColumn(
            state = if (showTerminals) terminalListState else listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        ) {
            item { AgentListNotice(uiState, tab, onRefresh) }
            for ((index, section) in visibleSections.withIndex()) {
                val label = section.heading
                if (section.terminal || label == null) {
                    items(section.panes, key = rowKey) { pane -> paneRow(pane) }
                } else {
                    item(key = section.key) {
                        // Folder keys are snapshot-local. Anchor disclosure to the session and group's first pane.
                        key(state.snapshot?.revision, workspace?.target, section.panes.first().rowKey) {
                            FolderCard(
                                label, section.panes, state, rowKey, paneRow, onStartAgent, mutating,
                                modifier = Modifier.padding(top = if (index == 0) 0.dp else 24.dp),
                            )
                        }
                    }
                }
            }
        }
        if (!showTerminals) {
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { onOpenProject?.invoke() },
                    enabled = onOpenProject != null && !mutating,
                ) {
                    Text("Open project")
                }
                if (onResumeSavedChat != null) {
                    TextButton(onClick = onResumeSavedChat, enabled = !mutating) { Text("Resume saved chat") }
                }
            }
        }
    }
}

@Composable
private fun AgentListNotice(uiState: AgentListUiState, tab: AgentListTab, onRefresh: () -> Unit) {
    val state = uiState.connection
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
            uiState.actionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            state.uncertainMessage?.let { Text(it) }
            ClosePaneNotice(state)
            uiState.launchMessage?.let { Text(it) }
            val guidance = if (tab == AgentListTab.TERMINALS) uiState.terminalsGuidance else uiState.agentsGuidance
            if (guidance != null) Text(guidance, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (state.snapshot?.workspace != null) TextButton(onClick = onRefresh, enabled = uiState.canRefresh) { Text("Refresh") }
    }
}

@Composable
private fun FolderCard(
    label: String,
    panes: List<WorkspacePane>,
    state: WorkspaceState,
    rowKey: ((WorkspacePane) -> String)?,
    paneRow: @Composable (WorkspacePane) -> Unit,
    onStartAgent: (WorkspacePane) -> Unit,
    mutating: Boolean,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    val isProject = panes.first().folder != null
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Collapse" else "Expand") { expanded = !expanded }
                .semantics {
                    heading()
                    stateDescription = if (expanded) "Expanded" else "Collapsed"
                }
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isProject) {
                Icon(painterResource(R.drawable.ic_agent_folder), null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
            }
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium, fontFamily = PlexMono, fontWeight = FontWeight.SemiBold)
                Text(
                    if (panes.size == 1) "1 agent" else "${panes.size} agents",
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
            for ((index, pane) in panes.withIndex()) {
                key(rowKey?.invoke(pane) ?: index) {
                    paneRow(pane)
                }
            }
        }
        if (expanded && isProject && state.snapshot?.startAgentEnabled == true) {
            val anchor = panes.firstOrNull { state.startAgentTarget(it) != null }
            OutlinedButton(
                onClick = { anchor?.let(onStartAgent) },
                enabled = !mutating && anchor != null,
                modifier = Modifier.heightIn(min = 24.dp).padding(horizontal = 12.dp),
            ) {
                Icon(painterResource(R.drawable.ic_add), contentDescription = null, modifier = Modifier.size(18.dp))
                Text("Start agent", modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

@Composable
private fun AgentPaneRow(
    pane: WorkspacePane,
    state: WorkspaceState,
    onSelectPane: (PaneTarget) -> Unit,
    closeAction: CustomAccessibilityAction?,
) {
    val terminal = pane.mode == PaneMode.TERMINAL
    val target = if (terminal) state.paneTarget(pane) else state.chatTarget(pane)
    val unread = pane.unread && !state.stale
    val topic = pane.topic.takeUnless { terminal || state.stale }
    val activity = pane.activity.takeIf { target != null }
    val indicator = when {
        activity == PaneActivity.NEEDS_INPUT -> PaneIndicator.NEEDS_INPUT
        activity == PaneActivity.PERMISSION -> PaneIndicator.PERMISSION
        activity == PaneActivity.BUSY -> PaneIndicator.WORKING
        unread -> PaneIndicator.UNREAD
        activity == PaneActivity.IDLE || activity == PaneActivity.DONE -> PaneIndicator.IDLE
        else -> null
    }
    val unavailable = target == null && !state.stale && pane.eligible
    val description = indicator?.description ?: when {
        state.stale -> "Stale"
        !pane.eligible -> "Blocked"
        unavailable -> "Unavailable"
        else -> null
    }
    val largeText = LocalDensity.current.fontScale > 1.2f
    val openLabel = when (pane.mode) {
        PaneMode.TERMINAL -> "Open terminal"
        PaneMode.PI -> "Open Pi chat"
        PaneMode.UNKNOWN -> "Check for Pi chat"
    }
    val action = if (target == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = openLabel) {
        onSelectPane(target)
    }
    val working = indicator == PaneIndicator.WORKING
    val rowSemantics = Modifier.semantics(mergeDescendants = true) {
        if (!working && description != null) stateDescription = description
        if (closeAction != null) customActions = listOf(closeAction)
    }
    Row(
        Modifier.fillMaxWidth().then(action).then(rowSemantics)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (terminal) {
            Icon(
                painterResource(R.drawable.ic_terminal),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Box(Modifier.size(24.dp)) {
                Icon(
                    painterResource(R.drawable.ic_agent_body),
                    contentDescription = null,
                    modifier = Modifier.matchParentSize(),
                    tint = pane.name?.let(::agentBodyColor) ?: MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Icon(
                    painterResource(R.drawable.ic_agent_details),
                    contentDescription = null,
                    modifier = Modifier.matchParentSize(),
                    tint = Color.Unspecified,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (terminal) {
                Text(
                    pane.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = PlexMono,
                )
                if (working) {
                    Text(
                        PaneIndicator.WORKING.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                val statusStyle = MaterialTheme.typography.bodySmall.toSpanStyle()
                    .copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    text = buildAnnotatedString {
                        append(pane.displayName)
                        if (working) withStyle(statusStyle) { append("  ·\u00A0${PaneIndicator.WORKING.description}") }
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            if (topic != null) {
                Text(
                    topic,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (largeText) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val blocker = when {
                !pane.eligible -> "A tmux hook blocks access. Check the tmux configuration on the PC."
                unavailable -> "Unavailable"
                else -> null
            }
            if (blocker != null) {
                Text(blocker, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AgentPaneIndicator(indicator)
    }
}

private val WorkspacePane.displayName: String
    get() = if (mode == PaneMode.TERMINAL) workingDirectory ?: "Terminal" else name ?: "Agent"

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
                if (travel >= threshold && revealed) onReveal?.invoke(false)
            },
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            content(onClose?.takeUnless { revealed }?.let { CustomAccessibilityAction("Close") { it(); true } })
        }
        AnimatedVisibility(visible = revealed, enter = expandHorizontally(), exit = shrinkHorizontally()) {
            TextButton(
                onClick = { if (revealed) onClose?.invoke() },
                enabled = revealed && onClose != null,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text("Close")
            }
        }
    }
}

private enum class PaneIndicator(val description: String) {
    IDLE("Idle"),
    WORKING("Working"),
    UNREAD("Unread"),
    NEEDS_INPUT("Needs input"),
    PERMISSION("Permission required"),
}

@Composable
private fun AgentPaneIndicator(indicator: PaneIndicator?) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.width(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        when (indicator) {
            PaneIndicator.IDLE -> Box(Modifier.size(12.dp).border(1.dp, colors.outline, CircleShape))
            PaneIndicator.WORKING -> CircularProgressIndicator(Modifier.size(12.dp), color = colors.primary, strokeWidth = 2.dp)
            PaneIndicator.UNREAD -> Box(Modifier.size(12.dp).background(colors.primary, CircleShape))
            PaneIndicator.NEEDS_INPUT, PaneIndicator.PERMISSION -> {
                val needsInput = indicator == PaneIndicator.NEEDS_INPUT
                Box(
                    Modifier.size(14.dp).border(1.5.dp, colors.tertiary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(width = if (needsInput) 2.dp else 4.dp, height = if (needsInput) 6.dp else 4.dp)
                            .background(colors.tertiary, CircleShape),
                    )
                }
            }
            null -> Unit
        }
    }
}

private val WorkspacePane.rowKey get() = "pane:$windowId:$paneId"

private const val TerminalsHeading = "Terminals"

internal data class PaneSection(
    val heading: String?,
    val panes: List<WorkspacePane>,
    val terminal: Boolean = false,
) {
    val key: String? get() = if (terminal) "terminals" else heading?.let { "group:$it" }
}

internal fun paneSections(panes: List<WorkspacePane>): List<PaneSection> {
    val (terminals, candidates) = panes.partition { it.mode == PaneMode.TERMINAL }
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
            add(PaneSection(label, rows))
        }
        if (ungrouped.isNotEmpty()) add(PaneSection(ungroupedLabel, ungrouped))
        if (terminals.isNotEmpty()) add(PaneSection(TerminalsHeading, terminals, terminal = true))
    }
}
