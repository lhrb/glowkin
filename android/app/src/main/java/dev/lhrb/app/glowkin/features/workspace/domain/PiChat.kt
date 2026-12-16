package dev.lhrb.app.glowkin.features.workspace.domain

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint

internal data class PiWorkspaceTarget(
    val endpoint: Endpoint,
    val pane: PaneTarget,
    val bridgeRevision: String,
    val instanceId: String,
)

internal enum class ChatRole { USER, ASSISTANT, TOOL }
internal enum class PiActivity { IDLE, WORKING, COMPACTING, RESPOND_ON_PC }
internal enum class PiToolState { RUNNING, FINISHED, FAILED }
internal data class PiToolRun(val id: String, val tool: String, val state: PiToolState)

internal enum class PiAssistantOutcome { LIMIT, ERROR, ABORTED, TRUNCATED }
internal enum class PiSubagentState {
    QUEUED, RUNNING, COMPLETED, STOPPED, FAILED;

    val active: Boolean get() = this == QUEUED || this == RUNNING
}
internal enum class PiSubagentStopReason(val state: PiSubagentState) {
    TURN_LIMIT(PiSubagentState.STOPPED),
    CANCELLED(PiSubagentState.STOPPED),
    FAILED(PiSubagentState.FAILED),
}
internal data class PiSubagent(
    val id: String,
    val type: String,
    val task: String?,
    val state: PiSubagentState,
    val toolUses: Int?,
    val stopReason: PiSubagentStopReason? = null,
    val turnsUsed: Int? = null,
    val turnLimit: Int? = null,
    val waitingForAnswer: Boolean = false,
) {
    init {
        require(stopReason == null || stopReason.state == state)
        require(turnsUsed == null || (state != PiSubagentState.QUEUED && turnsUsed in 0..1_000_000))
        require(turnLimit == null || (turnLimit in 1..1_000_000 && turnsUsed != null && turnsUsed <= turnLimit))
        require(!waitingForAnswer || state == PiSubagentState.COMPLETED)
    }
}
internal data class PiCurrentTool(val name: String, val target: String?)
internal data class PiChatWork(
    val tool: PiCurrentTool?,
    val promptTitle: String?,
    val subagents: List<PiSubagent>?,
)

internal data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val text: String,
    val tool: String?,
    val textComplete: Boolean = true,
    val toolState: PiToolState? = null,
    val outcome: PiAssistantOutcome? = null,
)
internal data class PiChatSnapshot(
    val instanceId: String,
    val draftRevision: String,
    val draft: String?,
    val messages: List<ChatMessage>,
    val subagents: List<String>?,
    val activity: PiActivity,
    val queued: Boolean,
    val inputEnabled: Boolean,
    val sendEpoch: String? = null,
    val model: String? = null,
    val toolRuns: List<PiToolRun> = emptyList(),
    val stopRevision: String? = null,
    val work: PiChatWork? = null,
) {
    val editableDraft: PiDraftBasis?
        get() = draft?.takeIf { inputEnabled && (activity == PiActivity.IDLE || activity == PiActivity.WORKING) }
            ?.let { PiDraftBasis(instanceId, draftRevision, it) }
}

internal data class PiDraftBasis(val instanceId: String, val revision: String, val text: String)
// A new edit window after a blocker gets a new permit even if Pi's draft revision did not change.
internal class PiDraftPermit(val basis: PiDraftBasis)
internal data class PiDraftEdit(val permit: PiDraftPermit, val text: String) {
    val basis: PiDraftBasis get() = permit.basis
}

internal enum class PiChatPause { UNAVAILABLE, CONFLICT, SYNCING, UNCERTAIN, INPUT_DISABLED }

internal sealed interface PiPaneRoute {
    data object NoStructuredChat : PiPaneRoute
    data object Exited : PiPaneRoute
    data class Chat(
        val instanceId: String? = null,
        val snapshot: PiChatSnapshot? = null,
        val pause: PiChatPause? = null,
        private val permit: PiDraftPermit? = snapshot?.editableDraft?.let(::PiDraftPermit),
    ) : PiPaneRoute {
        val stoppableRun: PiStopRun? get() = snapshot?.takeIf {
            pause == null && it.instanceId == instanceId && it.inputEnabled && it.activity == PiActivity.WORKING
        }?.let { chat -> chat.stopRevision?.let { PiStopRun(chat.instanceId, it) } }

        val editableDraft: PiDraftPermit? get() = permit?.takeIf { pause == null }

        fun accepts(edit: PiDraftEdit): Boolean = editableDraft === edit.permit &&
            edit.basis.text != edit.text && isValidPiDraft(edit.text)

        fun afterWrite(outcome: ChangeOutcome): Chat = copy(pause = when (outcome) {
            ChangeOutcome.APPLIED -> PiChatPause.SYNCING
            ChangeOutcome.TARGET_UNAVAILABLE -> PiChatPause.CONFLICT
            ChangeOutcome.REJECTED, ChangeOutcome.LAST_PANE -> PiChatPause.INPUT_DISABLED
            ChangeOutcome.UNCERTAIN, ChangeOutcome.RECONCILIATION_REQUIRED -> PiChatPause.UNCERTAIN
            ChangeOutcome.NOT_CONNECTED -> PiChatPause.UNAVAILABLE
        })

        fun afterRead(result: PiChatRead): PiPaneRoute = when (result) {
            is PiChatRead.Available -> if (instanceId == null || instanceId == result.snapshot.instanceId) {
                val basis = result.snapshot.editableDraft
                val newPermit = editableDraft?.takeIf { it.basis == basis } ?: basis?.let(::PiDraftPermit)
                Chat(result.snapshot.instanceId, result.snapshot, permit = newPermit)
            } else unavailable()
            PiChatRead.Unsupported -> if (instanceId == null) NoStructuredChat else unavailable()
            PiChatRead.Exited -> if (instanceId != null) Exited else unavailable()
            PiChatRead.Conflict, PiChatRead.Unavailable -> unavailable()
        }

        fun unavailable(): Chat = Chat(
            instanceId,
            pause = if (pause == PiChatPause.UNCERTAIN) pause else PiChatPause.UNAVAILABLE,
        )
    }
}

internal sealed interface PiChatRead {
    data class Available(val snapshot: PiChatSnapshot, val unreadToken: String? = null) : PiChatRead
    data object Unsupported : PiChatRead
    data object Exited : PiChatRead
    data object Conflict : PiChatRead
    data object Unavailable : PiChatRead
}

internal fun isValidPiDraft(text: String): Boolean = text.length <= 16384 &&
    text.none { (it.isISOControl() && it != '\n' && it != '\t') || it == '\u2028' || it == '\u2029' } &&
    Charsets.UTF_8.newEncoder().canEncode(text) && text.toByteArray(Charsets.UTF_8).size <= 16384
