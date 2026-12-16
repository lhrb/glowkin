package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.terminal

import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.TerminalRead

internal enum class TerminalStatus { LOADING, LIVE, REFRESHING, UNAVAILABLE, TARGET_UNAVAILABLE, WAITING_FOR_PI }

internal data class TerminalPane(
    val output: String? = null,
    val status: TerminalStatus = TerminalStatus.LOADING,
    val draft: String = "",
    val sendOutcome: ChangeOutcome? = null,
) {
    fun afterRead(read: TerminalRead): TerminalPane {
        if (status == TerminalStatus.WAITING_FOR_PI) return this
        return when (read) {
            is TerminalRead.Output -> copy(output = read.text, status = TerminalStatus.LIVE)
            TerminalRead.PiDetected -> copy(status = TerminalStatus.WAITING_FOR_PI)
            TerminalRead.TargetUnavailable -> copy(status = TerminalStatus.TARGET_UNAVAILABLE)
            TerminalRead.Unavailable -> copy(status = TerminalStatus.UNAVAILABLE)
        }
    }

    fun afterSend(outcome: ChangeOutcome, command: Boolean): TerminalPane = copy(
        draft = if (command && (outcome == ChangeOutcome.APPLIED || outcome == ChangeOutcome.UNCERTAIN)) "" else draft,
        sendOutcome = outcome,
    )
}
