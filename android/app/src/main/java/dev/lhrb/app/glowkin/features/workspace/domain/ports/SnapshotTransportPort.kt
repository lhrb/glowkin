package dev.lhrb.app.glowkin.features.workspace.domain.ports

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.workspace.domain.Snapshot

interface SnapshotTransportPort {
    fun fetch(endpoint: Endpoint): Snapshot
}
