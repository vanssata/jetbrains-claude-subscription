package dev.vanssa.claudeacp

/**
 * A second Claude login, run as an agent of its own. Claude Code keeps its login and settings
 * in `CLAUDE_CONFIG_DIR`, and Air offers no way to set that per chat, so the picker gets one
 * entry per directory.
 *
 * [name] ends up in the agent name, which the IDE turns into the agent id, so renaming a
 * profile starts its chats over, like renaming the agent does.
 */
data class AccountProfile(val name: String, val dir: String) {

    fun encode(): String = "$name=$dir"

    fun agentName(displayName: String): String = "$displayName ($name)"

    /** Names the launcher file; the name itself may hold characters a file name cannot. */
    val slug: String get() = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "profile" }

    /** `~` expanded: the agent's environment is not a shell, so it would stay literal. */
    fun resolvedDir(home: String = System.getProperty("user.home")): String = when {
        dir == "~" -> home
        dir.startsWith("~/") || dir.startsWith("~\\") -> home.trimEnd('/', '\\') + "/" + dir.substring(2)
        else -> dir
    }

    companion object {
        fun decode(line: String): AccountProfile? {
            val (name, dir) = line.split('=', limit = 2).takeIf { it.size == 2 }?.map(String::trim) ?: return null
            return if (name.isEmpty() || dir.isEmpty()) null else AccountProfile(name, dir)
        }
    }
}
