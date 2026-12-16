package dev.lhrb.app.glowkin

import dev.lhrb.app.glowkin.features.connection.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState

internal val ConnectionState.uncertainMessage: String?
    get() = "The Pi draft may have changed. Check it on the PC.".takeIf { changeOutcome == ChangeOutcome.UNCERTAIN }
