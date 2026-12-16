package dev.lhrb.app.glowkin

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
internal data object Agents : NavKey

@Serializable
internal data object BridgeSettings : NavKey

// Never save the window name, endpoint, or conversation data in the back stack.
@Serializable
internal data class PaneDetail(val windowId: String, val paneId: String) : NavKey

@Serializable
internal data class ResumeSavedChat(val inCurrentFolder: Boolean) : NavKey

@Serializable
internal data class DemoChat(val sampleId: String) : NavKey
