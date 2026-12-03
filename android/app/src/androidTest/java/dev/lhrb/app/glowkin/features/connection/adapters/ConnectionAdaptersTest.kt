package dev.lhrb.app.glowkin.features.connection.adapters

import androidx.test.platform.app.InstrumentationRegistry
import dev.lhrb.app.glowkin.features.connection.adapters.outbound.endpoint.SharedPreferencesEndpointStore
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import org.junit.Assert.*
import org.junit.Test

class ConnectionAdaptersTest {
    @Test fun endpointSurvivesAdapterRecreationAndReplacement() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("connection-adapter-test", 0)
        preferences.edit().clear().commit()
        try {
            assertNull(SharedPreferencesEndpointStore(preferences).load())
            val first = Endpoint.parse("pc.tail123.ts.net", 8787)
            SharedPreferencesEndpointStore(preferences).save(first)
            assertEquals(first, SharedPreferencesEndpointStore(preferences).load())
            val replacement = Endpoint.parse("fd7a:115c:a1e0::1234", 65535)
            SharedPreferencesEndpointStore(preferences).save(replacement)
            assertEquals(replacement, SharedPreferencesEndpointStore(preferences).load())
        } finally {
            preferences.edit().clear().commit()
        }
    }
}
