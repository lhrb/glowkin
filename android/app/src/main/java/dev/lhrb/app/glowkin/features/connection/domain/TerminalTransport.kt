package dev.lhrb.app.glowkin.features.connection.domain

sealed interface TerminalRead {
    data class Output(val text: String) : TerminalRead
    data object PiDetected : TerminalRead
    data object TargetUnavailable : TerminalRead
    data object Unavailable : TerminalRead
}

enum class TerminalInputKey { ENTER, ESCAPE, UP, DOWN, LEFT, RIGHT }
