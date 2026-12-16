package dev.lhrb.app.glowkin.features.workspace.adapters.inbound.android

import dev.lhrb.app.glowkin.features.workspace.domain.ChangeOutcome
import dev.lhrb.app.glowkin.features.workspace.domain.WorkspaceState

internal val WorkspaceState.uncertainMessage: String?
    get() = "The Pi draft may have changed. Check it on the PC.".takeIf { feedback.changeOutcome == ChangeOutcome.UNCERTAIN }
