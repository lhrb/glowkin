package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.PiActivity
import dev.lhrb.app.glowkin.features.connection.domain.PiChatSnapshot
import dev.lhrb.app.glowkin.features.connection.domain.PiPaneRoute
import dev.lhrb.app.glowkin.features.connection.domain.PiStopOutcome
import dev.lhrb.app.glowkin.features.connection.domain.PiStopRun

internal data class PiStopView(
    val run: PiStopRun? = null,
    val enabled: Boolean = false,
    val pending: Boolean = false,
    val outcome: PiStopOutcome? = null,
)

/** Main-owned delivery tracking. Only chat reads can change the displayed Pi activity or draft. */
internal class PiStopRequests {
    class Request(val selection: PaneSelection, val run: PiStopRun) {
        fun canDispatch(current: PaneSelection?, state: ConnectionState): Boolean =
            selection === current && selection.liveStopRun(state) == run
    }

    private var pending: Request? = null
    private val accepted = mutableMapOf<PiConversation, String>()
    private var feedback: Pair<PiConversation, PiStopOutcome>? = null

    fun view(chosen: PaneSelection, state: ConnectionState, shown: PiPaneRoute.Chat?, locked: Boolean): PiStopView {
        val conversation = shown?.instanceId?.let { chosen.conversation(it) }
        val run = shown?.stoppableRun?.takeIf { !locked && it == chosen.liveStopRun(state) }
        return PiStopView(
            run = run,
            enabled = run != null && pending == null && accepted[conversation] != run.revision,
            pending = pending?.let { it.selection.conversation(it.run.instanceId) == conversation } == true,
            outcome = feedback?.takeIf { it.first == conversation }?.second,
        )
    }

    fun begin(chosen: PaneSelection, state: ConnectionState, shown: PiStopRun): Request? {
        if (pending != null || chosen.liveStopRun(state) != shown ||
            accepted[chosen.conversation(shown.instanceId)] == shown.revision) return null
        feedback = null
        return Request(chosen, shown).also { pending = it }
    }

    fun finish(request: Request, outcome: PiStopOutcome) {
        if (pending !== request) return
        pending = null
        val conversation = request.selection.conversation(request.run.instanceId)
        if (outcome == PiStopOutcome.ACCEPTED) accepted[conversation] = request.run.revision
        else feedback = conversation to outcome
    }

    fun observed(chosen: PaneSelection, snapshot: PiChatSnapshot) {
        val conversation = chosen.conversation(snapshot.instanceId)
        val previous = accepted[conversation] ?: return
        // Editor focus can temporarily hide the token; omission alone is not a new run.
        if (snapshot.activity != PiActivity.WORKING ||
            (snapshot.stopRevision != null && snapshot.stopRevision != previous)) accepted.remove(conversation)
    }

    fun exited(chosen: PaneSelection, instanceId: String) {
        accepted.remove(chosen.conversation(instanceId))
    }

    private fun PaneSelection.conversation(instanceId: String) = PiConversation(endpoint, target, instanceId)
}
