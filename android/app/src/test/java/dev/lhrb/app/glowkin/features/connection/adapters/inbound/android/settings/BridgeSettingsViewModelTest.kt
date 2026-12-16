package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.ConnectionPresentation
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionError
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionState
import dev.lhrb.app.glowkin.features.connection.domain.ConnectionStatus
import dev.lhrb.app.glowkin.features.connection.domain.Endpoint
import dev.lhrb.app.glowkin.features.connection.domain.InvalidEndpoint
import dev.lhrb.app.glowkin.features.connection.domain.Snapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeSettingsViewModelTest {
    private val savedEndpoint = Endpoint.parse("original", 8787)
    private val replacement = Endpoint.parse("::1", 8788)
    private val actions = FakeActions()
    private val savedState = SavedStateHandle()
    private lateinit var model: BridgeSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        model = BridgeSettingsViewModel(actions, savedState)
    }

    @After fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test fun replacementLeavesSettingsOnlyAfterAFreshConnectionToTheRequestedEndpoint() = runTest {
        assertTrue(model.uiState.value.canLeave)
        assertFalse(model.leaveSettings(requireConfirmation = true))

        model.replace("[::1]", 8788)
        assertEquals(listOf(replacement), actions.replacements)
        actions.publish(savedEndpoint, ConnectionStatus.CONNECTED)
        runCurrent()
        assertTrue(model.uiState.value.showRecoveryGate)
        assertFalse(model.uiState.value.canLeave)
        assertFalse(model.leaveSettings())

        actions.publish(replacement, ConnectionStatus.CONNECTING)
        runCurrent()
        assertEquals("Connecting…", model.uiState.value.statusText)
        assertFalse(model.leaveSettings(requireConfirmation = true))

        actions.publish(replacement, ConnectionStatus.CONNECTED, stale = true)
        assertFalse(model.leaveSettings(requireConfirmation = true))
        actions.publish(replacement, ConnectionStatus.CONNECTED)
        runCurrent()
        assertTrue(model.uiState.value.reconnectConfirmed)

        // The UI can still show the last result after the connection is lost.
        actions.publish(replacement, ConnectionStatus.DISCONNECTED)
        assertFalse(model.leaveSettings(requireConfirmation = true))
        actions.publish(replacement, ConnectionStatus.CONNECTED)
        assertTrue(model.leaveSettings(requireConfirmation = true))
        runCurrent()
        assertFalse(model.uiState.value.showRecoveryGate)
        assertFalse(model.leaveSettings(requireConfirmation = true))
    }

    @Test fun failedRetryKeepsFeedbackAndRetainsTheRequestWithoutReplayingIt() = runTest {
        model.retry()
        assertFalse(model.leaveSettings(requireConfirmation = true))
        actions.publish(savedEndpoint, ConnectionStatus.DISCONNECTED, ConnectionError.UNREACHABLE)
        runCurrent()
        assertTrue(model.uiState.value.error.orEmpty().startsWith("Cannot reach the bridge"))
        assertTrue(model.uiState.value.canRetry)
        assertFalse(model.uiState.value.canLeave)

        model.viewModelScope.cancel()
        model = BridgeSettingsViewModel(actions, savedState)
        assertEquals(1, actions.retries)
        actions.publish(replacement, ConnectionStatus.CONNECTED)
        assertFalse(model.leaveSettings(requireConfirmation = true))
        actions.publish(savedEndpoint, ConnectionStatus.DISCONNECTED, ConnectionError.UNREACHABLE)
        model.retry()
        assertEquals(2, actions.retries)
        actions.publish(savedEndpoint, ConnectionStatus.CONNECTED)
        runCurrent()
        assertNull(model.uiState.value.error)
        assertTrue(model.leaveSettings(requireConfirmation = true))
    }

    @Test fun invalidInputKeepsTheConnectionAndDisconnectClearsThePendingRequest() = runTest {
        assertThrows(InvalidEndpoint::class.java) { model.replace("https://invalid", 8787) }
        assertTrue(actions.replacements.isEmpty())
        assertTrue(model.uiState.value.canLeave)

        model.retry()
        model.disconnect()
        runCurrent()
        assertTrue(model.uiState.value.showRecoveryGate)
        assertFalse(model.uiState.value.canLeave)
        actions.publish(savedEndpoint, ConnectionStatus.CONNECTED)
        assertFalse(model.leaveSettings(requireConfirmation = true))
        assertTrue(model.leaveSettings())
    }

    private inner class FakeActions : BridgeSettingsActions {
        override val presentation = MutableStateFlow(ConnectionPresentation())
        val replacements = mutableListOf<Endpoint>()
        var retries = 0

        init { publish(savedEndpoint, ConnectionStatus.CONNECTED) }

        override fun replace(endpoint: Endpoint) {
            replacements += endpoint
            publish(presentation.value.state.endpoint!!, ConnectionStatus.DISCONNECTED)
        }

        override fun retry() {
            retries++
            publish(presentation.value.state.endpoint!!, ConnectionStatus.DISCONNECTED)
        }

        override fun disconnect() {
            publish(presentation.value.state.endpoint!!, ConnectionStatus.DISCONNECTED)
        }

        fun publish(endpoint: Endpoint, status: ConnectionStatus, error: ConnectionError? = null, stale: Boolean = false) {
            presentation.value = ConnectionPresentation(
                state = ConnectionState(endpoint, status, Snapshot("revision"), stale, error),
                recovering = status != ConnectionStatus.CONNECTED,
            )
        }
    }
}
