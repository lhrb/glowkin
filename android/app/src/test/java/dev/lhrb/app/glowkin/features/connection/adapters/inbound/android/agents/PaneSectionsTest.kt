package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.agents

import dev.lhrb.app.glowkin.features.connection.domain.PaneMode
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceFolder
import dev.lhrb.app.glowkin.features.connection.domain.WorkspacePane
import org.junit.Assert.assertEquals
import org.junit.Test

class PaneSectionsTest {
    @Test fun changingTerminalFolderDoesNotChangeEitherSectionMembership() {
        val first = WorkspaceFolder("0", "Terminals")
        val second = WorkspaceFolder("1", "Other")
        val terminal = WorkspacePane("@1", "shell", "%1", first, mode = PaneMode.TERMINAL)
        val pi = WorkspacePane("@2", "pi", "%2", first, mode = PaneMode.PI)
        val legacy = WorkspacePane("@3", "legacy", "%3", second)

        for (window in listOf(terminal, terminal.copy(folder = second))) {
            val sections = paneSections(listOf(window, pi, legacy))
            assertEquals(listOf("Terminals (1)", "Other", "Terminals"), sections.map { it.heading })
            assertEquals(listOf(listOf(pi), listOf(legacy), listOf(window)), sections.map { it.panes })
        }
    }
}
