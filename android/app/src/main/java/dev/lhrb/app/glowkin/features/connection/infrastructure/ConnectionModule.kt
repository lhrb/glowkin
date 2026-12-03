package dev.lhrb.app.glowkin.features.connection.infrastructure

import android.content.Context
import android.content.SharedPreferences
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.components.ViewModelComponent
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.endpoint.SharedPreferencesEndpointStore
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.http.BridgeHttp
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.http.HttpSnapshotTransport
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionUseCase
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort
import dev.lhrb.app.glowkin.features.connection.domain.ports.SnapshotTransportPort

@Module
@InstallIn(ViewModelComponent::class)
internal abstract class ConnectionModule {
    @Binds
    abstract fun bindEndpointStore(store: SharedPreferencesEndpointStore): EndpointStorePort

    @Binds
    abstract fun bindSnapshotTransport(transport: HttpSnapshotTransport): SnapshotTransportPort

    companion object {
        @Provides
        fun provideConnectionPreferences(@ApplicationContext context: Context): SharedPreferences =
            context.getSharedPreferences("connection", Context.MODE_PRIVATE)

        @Provides
        fun provideBridgeHttp(): BridgeHttp = BridgeHttp()

        @Provides
        fun provideConnectionUseCase(store: EndpointStorePort, transport: SnapshotTransportPort): ConnectionUseCase =
            ConnectionUseCase(store, transport)
    }
}
