package dev.lhrb.app.glowkin.features.connection.domain

internal data class PiStopRun(val instanceId: String, val revision: String)

internal enum class PiStopOutcome { ACCEPTED, INVALID, DISABLED, UNSUPPORTED, STALE, EXITED, UNCERTAIN }
