package dev.lhrb.app.glowkin.features.connection.adapters.inbound.android.chat

import dev.lhrb.app.glowkin.features.connection.domain.*
import org.junit.Assert.*
import org.junit.Test

class PiComposerCommandsTest {
    private val implement = PiCommand("implement", PiCommandKind.PROMPT, "Implement a change.")
    private val plan = PiCommand("skill:plan-feature", PiCommandKind.SKILL, "Plan a change.")
    private val available = PiCommandList.Available(PiCommandCatalog("revision", listOf(implement, plan)))

    private class Harness {
        val lists = mutableListOf<PiCommandComposer.Discovery>()
        val runs = mutableListOf<PiCommandComposer.Attempt>()
        val commands = PiComposerCommands(
            list = { _, request -> lists.add(request) },
            run = { composer -> composer.begin()?.let(runs::add) ?: false },
        )
    }

    @Test fun leadingSlashDiscoversOnceAndFiltersByExactInvocation() = with(Harness()) {
        assertFalse(commands.edit("Try", "Try /implement"))
        assertFalse(commands.edit("/new", "/new literal PC draft"))
        assertFalse(commands.edit("", "/new pasted literally"))
        assertFalse(commands.edit("Keep my draft", "/Keep my draft"))
        assertTrue(commands.edit("", "/"))
        assertTrue(commands.edit("/", "/PLAN-FEATURE", wasLocal = false)) // Before the native editor redraws.
        assertEquals(1, lists.size)
        assertTrue(commands.view.loading)
        commands.listed(lists.single(), available)
        assertEquals(listOf(plan), commands.view.matches)
        assertFalse(commands.send())
        commands.closePicker()
        assertFalse(commands.view.blocksChatSend)
        assertTrue(runs.isEmpty())
    }

    @Test fun browsingWithAPcDraftStartsEmptyAndCancelRestoresTheDraft() = with(Harness()) {
        val pcDraft = "Keep the shared PC draft"
        commands.browse()
        assertEquals("", commands.view.editorText(pcDraft))
        assertTrue(commands.edit(pcDraft, "$pcDraft!", wasLocal = false)) // Ignore stale native callback.
        assertEquals("", commands.view.editorText(pcDraft))
        commands.listed(lists.single(), available)
        commands.closePicker()
        assertEquals(pcDraft, commands.view.editorText(pcDraft))
        commands.browse()
        commands.listed(lists.last(), available)
        assertTrue(commands.select(plan))
        assertEquals("", commands.view.editorText(pcDraft))
        commands.removeCommand()
        assertEquals(pcDraft, commands.view.editorText(pcDraft))
        assertTrue(commands.edit("", "late local arguments", wasLocal = true))
        assertFalse(commands.view.blocksChatSend)
        assertTrue(runs.isEmpty())
    }

    @Test fun explicitSendUsesTheSelectedNameAndLocalArgumentsAndConsumesTheList() = with(Harness()) {
        commands.edit("", "/")
        commands.edit("/", "/plan-feature daily export")
        commands.listed(lists.single(), available)
        assertTrue(commands.select(plan))
        assertEquals("daily export", commands.view.text)
        assertTrue(runs.isEmpty())
        assertTrue(commands.edit("daily export", "daily and weekly export"))
        assertTrue(commands.send())
        assertFalse(commands.send())
        val sent = runs.single()
        assertEquals("skill:plan-feature", sent.command.name)
        assertEquals("daily and weekly export", sent.arguments)
        assertEquals("revision", sent.revision)
        commands.finished(sent, PiCommandRun.HandedToPi)
        assertFalse(commands.view.blocksChatSend)
        assertFalse(commands.send())
        commands.browse()
        assertTrue(commands.view.loading)
        assertFalse(commands.select(plan))
        assertEquals(2, lists.size)
    }

    @Test fun uncertainHandoffRequiresReviewAndFreshSelectionWithoutClaimingFailure() = with(Harness()) {
        commands.browse()
        commands.listed(lists.single(), available)
        commands.select(plan)
        commands.edit("", "keep me local")
        commands.send()
        commands.invalidateRoute() // Background/disconnect while the mutation may be in flight.
        commands.finished(runs.single(), PiCommandRun.Uncertain)
        assertEquals("keep me local", commands.view.text)
        assertEquals(PiCommandRun.Uncertain, commands.view.outcome)
        assertFalse(commands.send())
        commands.browse()
        assertEquals(1, lists.size)
        commands.reviewedChat()
        assertNull(commands.view.outcome)
        assertEquals(2, lists.size)
        assertFalse(commands.send())
        commands.listed(lists.last(), available)
        commands.closePicker()
        assertFalse(commands.send())
        assertEquals("keep me local", commands.view.text)
        assertEquals(1, runs.size)
    }

    @Test fun reentryCanRestoreTheUncertainNoticeWithoutRetainingAnotherChatsArguments() = with(Harness()) {
        commands.restoreUncertainty()
        assertEquals(PiCommandRun.Uncertain, commands.view.outcome)
        assertNull(commands.view.text)
        commands.browse()
        assertTrue(lists.isEmpty())
        commands.reviewedChat()
        assertNull(commands.view.outcome)
        assertEquals(1, lists.size)
        assertTrue(runs.isEmpty())
    }

    @Test fun rejectedRunsAndRouteChangesPreserveArgumentsButCannotReuseThePreviousCatalog() = with(Harness()) {
        commands.browse()
        val old = lists.single()
        commands.closePicker()
        commands.browse()
        commands.listed(old, available)
        assertFalse(commands.select(plan))
        commands.listed(lists.last(), available)
        commands.select(plan)
        commands.edit("", "/keep this argument")
        commands.invalidateRoute()
        assertFalse(commands.send())
        commands.browse()
        commands.listed(lists.last(), available)
        commands.select(plan)
        assertTrue(commands.send())
        commands.finished(runs.single(), PiCommandRun.Rejected(PiCommandFailure.STALE))
        commands.removeCommand()
        assertEquals("/keep this argument", commands.view.text)
        assertTrue(commands.view.detachedArguments)
        assertFalse(commands.send())
        assertTrue(commands.edit("/keep this argument", ""))
        assertFalse(commands.view.blocksChatSend)
    }

    @Test fun emptyDisabledAndTransientCatalogsStayNonExecutableAndRefreshOnlyExplicitly() = with(Harness()) {
        commands.browse()
        commands.listed(lists.single(), PiCommandList.Available(PiCommandCatalog("revision", emptyList())))
        assertTrue(commands.view.emptyCatalog)
        assertFalse(commands.select(plan))
        for (error in listOf(PiCommandFailure.DISABLED, PiCommandFailure.UNSUPPORTED, PiCommandFailure.UNAVAILABLE)) {
            commands.refresh()
            commands.listed(lists.last(), PiCommandList.Failed(error))
            assertEquals(error, commands.view.listFailure)
            assertFalse(commands.send())
        }
        assertEquals(4, lists.size)
        assertTrue(runs.isEmpty())
    }

    @Test fun argumentsUseDraftEncodingAndUtf8ByteLimitWithoutAnyDraftWrite() = with(Harness()) {
        commands.browse()
        commands.listed(lists.single(), available)
        commands.select(plan)
        val tooLong = "é".repeat(8193)
        assertTrue(commands.edit("", tooLong))
        assertFalse(commands.send())
        assertTrue(commands.edit(tooLong, "a\u0000b"))
        assertFalse(commands.send())
        assertTrue(commands.edit("a\u0000b", "é".repeat(8192)))
        assertTrue(commands.send())
        assertEquals(16384, runs.single().arguments.toByteArray().size)
    }
}
