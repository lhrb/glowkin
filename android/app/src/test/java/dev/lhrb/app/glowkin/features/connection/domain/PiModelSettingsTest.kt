package dev.lhrb.app.glowkin.features.connection.domain

import org.junit.Assert.*
import org.junit.Test

class PiModelSettingsTest {
    @Test fun modelChoicesUseProviderAndIdAndCannotSelectUnlistedOrCurrentValues() {
        val first = PiModel("one", "shared", "Model")
        val second = PiModel("two", "shared", "Model")
        val settings = PiModelSettings("revision", listOf(first, second), first, "low", listOf("off", "low"))
        assertTrue(settings.isCurrent(PiModelChoice.Model("one", "shared")))
        assertFalse(settings.offers(PiModelChoice.Model("one", "shared")))
        assertTrue(settings.offers(PiModelChoice.Model("two", "shared")))
        assertFalse(settings.offers(PiModelChoice.Model("three", "shared")))
        assertFalse(settings.offers(PiModelChoice.Effort("low")))
        assertFalse(settings.offers(PiModelChoice.Effort("high")))
        assertTrue(settings.offers(PiModelChoice.Effort("off")))
        assertFalse(settings.copy(model = null, efforts = emptyList()).offers(PiModelChoice.Effort("off")))
    }

    @Test fun onlyAnIdleInputEnabledChatWithAnAvailableDraftAllowsModelChanges() {
        val chat = PiChatSnapshot("pi", "draft", "unsent", emptyList(), null, PiActivity.IDLE, false, true)
        assertTrue(chat.canChangeModelSettings)
        assertTrue(chat.copy(draft = "").canChangeModelSettings)
        assertFalse(chat.copy(inputEnabled = false).canChangeModelSettings)
        assertFalse(chat.copy(queued = true).canChangeModelSettings)
        assertFalse(chat.copy(draft = null).canChangeModelSettings)
        for (activity in PiActivity.entries - PiActivity.IDLE) {
            assertFalse(chat.copy(activity = activity).canChangeModelSettings)
        }
    }
}
