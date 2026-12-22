package dev.vanssa.claudeacp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountProfileTest {

    @Test
    fun `decodes name and directory and rejects incomplete lines`() {
        assertEquals(AccountProfile("team", "~/.claude-team"), AccountProfile.decode(" team = ~/.claude-team "))
        assertNull(AccountProfile.decode("team"))
        assertNull(AccountProfile.decode("=~/x"))
        assertNull(AccountProfile.decode("team="))
    }

    @Test
    fun `expands the home directory and names the agent`() {
        val profile = AccountProfile("team", "~/.claude-team")
        assertEquals("/home/me/.claude-team", profile.resolvedDir("/home/me"))
        assertEquals("Claude Subscription (team)", profile.agentName("Claude Subscription"))
        assertEquals("team", profile.slug)
    }

    @Test
    fun `launcher exports the config directory`() {
        val posix = AgentLauncher.posixLauncher("/n/node", "/n", listOf("x"), "/home/me/.claude-team")
        assertTrue("CLAUDE_CONFIG_DIR='/home/me/.claude-team'\nexport CLAUDE_CONFIG_DIR\n" in posix)
        assertTrue("set \"CLAUDE_CONFIG_DIR=C:\\c\"" in AgentLauncher.windowsLauncher("n", "b", listOf("x"), "C:\\c"))
    }
}
