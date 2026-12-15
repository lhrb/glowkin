package dev.lhrb.app.glowkin.features.connection.domain

sealed interface TerminalRead {
    data class Output(val text: String) : TerminalRead
    data object PiDetected : TerminalRead
    data object TargetUnavailable : TerminalRead
    data object Unavailable : TerminalRead
}

enum class TerminalInputKey { ENTER, ESCAPE, CTRL_C, UP, DOWN, LEFT, RIGHT }

internal enum class TerminalCommandError { NOT_SINGLE_LINE, INVALID_CHARACTERS, TOO_LONG }

internal fun validateTerminalCommand(text: String): TerminalCommandError? = when {
    text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' } -> TerminalCommandError.NOT_SINGLE_LINE
    !Charsets.UTF_8.newEncoder().canEncode(text) -> TerminalCommandError.INVALID_CHARACTERS
    text.toByteArray(Charsets.UTF_8).size > 256 -> TerminalCommandError.TOO_LONG
    else -> null
}
