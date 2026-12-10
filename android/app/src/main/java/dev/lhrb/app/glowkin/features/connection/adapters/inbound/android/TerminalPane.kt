package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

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

internal fun terminalCommandError(text: String): String? = when {
    text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } -> "Use one line without control characters."
    !Charsets.UTF_8.newEncoder().canEncode(text) -> "The command contains invalid characters."
    text.toByteArray(Charsets.UTF_8).size > 256 -> "Commands are limited to 256 UTF-8 bytes."
    else -> null
}
