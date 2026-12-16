package dev.lhrb.app.glowkin.features.connection.domain.ports

import dev.lhrb.app.glowkin.features.connection.domain.Endpoint

interface EndpointStorePort {
    fun load(): Endpoint?
    fun save(endpoint: Endpoint)
}
