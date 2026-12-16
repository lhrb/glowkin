package dev.lhrb.app.glowkin.features.workspace.infrastructure

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.components.ViewModelComponent
import dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http.BridgeHttp
import dev.lhrb.app.glowkin.features.workspace.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.workspace.domain.ports.SnapshotTransportPort

@Module
@InstallIn(ViewModelComponent::class)
internal abstract class WorkspaceModule {
    @Binds
    abstract fun bindSnapshotTransport(transport: HttpSnapshotTransport): SnapshotTransportPort

    companion object {
        @Provides
        fun provideBridgeHttp(): BridgeHttp = BridgeHttp()
    }
}
