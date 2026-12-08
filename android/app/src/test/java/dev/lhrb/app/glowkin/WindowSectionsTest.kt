package dev.lhrb.app.glowkin

import dev.lhrb.app.glowkin.features.connection.domain.WindowMode
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceFolder
import dev.lhrb.app.glowkin.features.connection.domain.WorkspaceWindow
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowSectionsTest {
    @Test fun changingTerminalFolderDoesNotChangeEitherSectionMembership() {
        val first = WorkspaceFolder("0", "Terminals")
        val second = WorkspaceFolder("1", "Other")
        val terminal = WorkspaceWindow("@1", "shell", "%1", first, mode = WindowMode.TERMINAL)
        val pi = WorkspaceWindow("@2", "pi", "%2", first, mode = WindowMode.PI)
        val legacy = WorkspaceWindow("@3", "legacy", "%3", second)

        for (window in listOf(terminal, terminal.copy(folder = second))) {
            val sections = windowSections(listOf(window, pi, legacy))
            assertEquals(listOf("Terminals (1)", "Other", "Terminals"), sections.map { it.heading })
            assertEquals(listOf(listOf(pi), listOf(legacy), listOf(window)), sections.map { it.windows })
        }
    }
}
