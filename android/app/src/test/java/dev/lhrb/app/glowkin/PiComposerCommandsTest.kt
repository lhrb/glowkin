package dev.lhrb.app.glowkin

import org.junit.Assert.*
import org.junit.Test

class PiComposerCommandsTest {
    private val implement = PiSlashCommand("/implement", "/implement", "Implement a change.")
    private val plan = PiSlashCommand("/skill:plan-feature", "Plan feature", "Plan a change.")
    private val newChat = PiSlashCommand("/new", "New chat", "Start a conversation.")
    private val catalog = listOf(implement, plan, newChat)
    private val sent = mutableListOf<Pair<String, String>>()
    private var newChats = 0
    private val commands = PiComposerCommands(catalog, { invocation, args -> sent.add(invocation to args) }, { newChats++ })

    @Test fun leadingSlashFiltersByCanonicalNameAndBrowseShowsAllCommands() {
        assertFalse(commands.edit("Try /implement"))
        assertFalse(commands.pickerOpen)
        assertFalse(commands.blocksChatSend)
        assertTrue(commands.edit("/PLAN-FEATURE"))
        assertTrue(commands.pickerOpen)
        assertTrue(commands.blocksChatSend)
        assertEquals(listOf(plan), commands.matches)
        commands.browse()
        assertEquals(catalog, commands.matches)
        assertTrue(commands.edit("/missing"))
        assertTrue(commands.matches.isEmpty())
        commands.closePicker()
        assertNull(commands.text)
        assertFalse(commands.blocksChatSend)
    }

    @Test fun selectionKeepsArgumentsLocalAndOnlyExplicitSendInvokesCanonicalSkill() {
        assertTrue(commands.edit("/plan-feature daily export"))
        commands.select(plan)
        assertFalse(commands.pickerOpen)
        assertEquals(plan, commands.prompt)
        assertEquals("daily export", commands.text)
        assertTrue(commands.blocksChatSend)
        assertTrue(sent.isEmpty())
        assertTrue(commands.edit("daily and weekly export"))
        commands.sendPrompt()
        assertEquals(listOf("/skill:plan-feature" to "daily and weekly export"), sent)
        assertNull(commands.prompt)
        assertFalse(commands.blocksChatSend)
    }

    @Test fun removingChipPreservesArgumentsWithoutReclassifyingThemAsChat() {
        commands.browse()
        commands.select(implement)
        assertTrue(commands.edit("/keep this argument"))
        assertFalse(commands.pickerOpen)
        commands.removePrompt()
        assertNull(commands.prompt)
        assertEquals("/keep this argument", commands.text)
        assertTrue(commands.blocksChatSend)
        assertTrue(commands.edit("/keep this argument too"))
        assertFalse(commands.pickerOpen)
        commands.sendPrompt()
        assertTrue(sent.isEmpty())
        commands.browse()
        commands.select(plan)
        assertEquals("/keep this argument too", commands.text)
        commands.removePrompt()
        assertTrue(commands.edit(""))
        assertFalse(commands.blocksChatSend)
    }

    @Test fun newChatRequiresConfirmationAndNeverSelectsAPrompt() {
        assertTrue(commands.edit("/new"))
        commands.select(newChat)
        assertTrue(commands.confirmingNewChat)
        assertFalse(commands.pickerOpen)
        assertNull(commands.prompt)
        assertEquals(0, newChats)
        commands.dismissNewChat()
        assertTrue(commands.pickerOpen)
        assertEquals("/new", commands.text)
        commands.select(newChat)
        commands.confirmNewChat()
        assertEquals(1, newChats)
        assertFalse(commands.confirmingNewChat)
        assertFalse(commands.blocksChatSend)
        assertTrue(sent.isEmpty())
    }
}
