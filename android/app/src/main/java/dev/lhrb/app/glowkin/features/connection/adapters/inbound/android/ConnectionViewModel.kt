package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

// Rotation must not start a second worker or forget an outstanding delivery. No view is retained.
@HiltViewModel
internal class ConnectionViewModel @Inject constructor(val connection: ConnectionController) : ViewModel() {
    override fun onCleared() { connection.close() }
}
