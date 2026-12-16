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
import dev.lhrb.app.glowkin.features.connection.domain.ports.EndpointStorePort

@Module
@InstallIn(ViewModelComponent::class)
internal abstract class ConnectionModule {
    @Binds
    abstract fun bindEndpointStore(store: SharedPreferencesEndpointStore): EndpointStorePort

    companion object {
        @Provides
        fun provideConnectionPreferences(@ApplicationContext context: Context): SharedPreferences =
            context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    }
}
