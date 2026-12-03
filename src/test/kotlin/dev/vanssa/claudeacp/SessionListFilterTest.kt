package dev.vanssa.claudeacp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/** Runs the real filter in front of a fake agent, the way the launcher does. */
class SessionListFilterTest {

    @TempDir
    lateinit var dir: Path

    private val node = findNode()

    @BeforeEach
    fun needsNode() = assumeTrue(node != null, "no node found")

    @Test
    fun `Air is not offered the session list`() {
        val lines = run(agentPrinting(AIR_RESPONSE, LATER_MESSAGE)).stdout.lines()

        val result = JsonParser.parseString(lines[0]).asJsonObject.getAsJsonObject("result")
        val session = result.getAsJsonObject("agentCapabilities").getAsJsonObject("sessionCapabilities")
        assertEquals(setOf("resume"), session.keySet())
        assertEquals(listOf("diffPatch", "sessionRename"), airCapabilities(result))
        assertEquals(LATER_MESSAGE, lines[1])
    }

    /** AI Assistant has no other source for its history. */
    @Test
    fun `another client's response passes unchanged`() {
        assertEquals("$OTHER_RESPONSE\n$LATER_MESSAGE\n", run(agentPrinting(OTHER_RESPONSE, LATER_MESSAGE)).stdout)
    }

    /** Only the first response is the handshake; chat text may well quote another. */
    @Test
    fun `nothing is changed after the handshake`() {
        assertEquals(AIR_RESPONSE, run(agentPrinting(OTHER_RESPONSE, AIR_RESPONSE)).stdout.lines()[1])
    }

    @Test
    fun `output before the handshake and without a final newline survives`() {
        assertEquals("not json\nрязан", run("process.stdout.write('not json\\nрязан')").stdout)
    }

    @Test
    fun `the login command's output is not touched`() {
        assertEquals("$AIR_RESPONSE\n", run(agentPrinting(AIR_RESPONSE), "--cli", "auth", "login").stdout)
    }

    @Test
    fun `arguments, stdin and the exit code pass through`() {
        val agent = "process.stdin.on('data', d => process.stdout.write(process.argv[2] + ' ' + d))" +
            ".on('end', () => process.exit(7))"

        val outcome = run(agent, "-y", input = "ping\n")

        assertEquals("-y ping\n", outcome.stdout)
        assertEquals(7, outcome.exitCode)
    }

    /** The launcher no longer turns into the agent, so stopping it must still stop the agent. */
    @Test
    fun `stopping the filter stops the agent`() {
        assumeTrue(!System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val process = start("console.log(process.pid); setInterval(() => {}, 1000)")
        val agent = ProcessHandle.of(process.inputStream.bufferedReader().readLine().toLong()).orElseThrow()

        process.destroy()

        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertFalse(agent.isAlive)
    }

    /**
     * npx dies from SIGTERM at once and leaves the agent running until its stdin closes.
     * Waiting for that agent's output would keep the filter up, and the IDE waiting.
     */
    @Test
    fun `stopping the filter does not wait for what the agent left running`() {
        assumeTrue(!System.getProperty("os.name").orEmpty().startsWith("Windows"))
        val process = start(
            "require('child_process').spawn(process.execPath, ['-e', 'process.stdin.resume()'], {stdio: 'inherit'})" +
                ".on('spawn', () => console.log('ready'))",
        )
        process.inputStream.bufferedReader().readLine()

        process.terminate()

        val stopped = process.waitFor(5, TimeUnit.SECONDS)
        process.outputStream.close()
        assertTrue(stopped)
    }

    /** The IDE reports a crash only once the launcher is gone, and npx can fail before its agent does. */
    @Test
    fun `a failed start is reported although the agent is still running`() {
        val process = start(
            "require('child_process').spawn(process.execPath, ['-e', 'process.stdin.resume()'], {stdio: 'inherit'})" +
                ".on('spawn', () => { process.stdout.write('last words'); process.exit(3) })",
        )

        val stopped = process.waitFor(10, TimeUnit.SECONDS)
        process.outputStream.close()
        assertTrue(stopped)
        assertEquals(3, process.exitValue())
        assertEquals("last words", process.inputStream.bufferedReader().readText())
    }

    /** SIGTERM alone: [Process.destroy] also closes the pipes, which ends the agent by itself. */
    private fun Process.terminate() {
        ProcessBuilder("kill", "-TERM", pid().toString()).start().waitFor()
    }

    private class Outcome(val stdout: String, val exitCode: Int)

    private fun run(agent: String, vararg args: String, input: String = ""): Outcome {
        val process = start(agent, *args)
        process.outputStream.use { it.write(input.toByteArray()) }
        val stdout = process.inputStream.bufferedReader().readText()
        return Outcome(stdout, process.waitFor())
    }

    private fun start(agent: String, vararg args: String): Process {
        val filter = dir.resolve("filter.cjs")
        filter.writeText(javaClass.getResource("session-list-filter.cjs")!!.readText())
        val script = dir.resolve("agent.cjs")
        script.writeText(agent)
        return ProcessBuilder(node, filter.toString(), script.toString(), *args)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
    }

    private fun agentPrinting(vararg lines: String) = lines.joinToString("\n") { "console.log('$it')" }

    private fun airCapabilities(result: JsonObject): List<String> =
        result.getAsJsonObject("_meta").getAsJsonObject("jetbrains").getAsJsonObject("air")
            .getAsJsonArray("capabilities").map { it.asString }

    /** PATH, then the runtime the IDE downloads: the only node on some machines, as in `handshake.sh`. */
    private fun findNode(): String? {
        val onPath = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .flatMap { listOf(File(it, "node"), File(it, "node.exe")) }
        val runtimes = File(System.getProperty("user.home"), ".cache/JetBrains").listFiles().orEmpty()
            .flatMap { File(it, "acp-agents/.runtimes/node").listFiles().orEmpty().toList() }
            .map { File(it, "bin/node") }
        return (onPath + runtimes).firstOrNull { it.isFile && it.canExecute() }?.path
    }

    private companion object {
        const val AIR_RESPONSE =
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":""" +
                """{"list":{},"resume":{}}},"_meta":{"jetbrains":{"air":{"version":1,"capabilities":["diffPatch",""" +
                """"sessionIndex","sessionBatchGet","sessionRename","sessionListSubscribe"]}}}}}"""
        const val OTHER_RESPONSE =
            """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":""" +
                """{"list":{},"resume":{}}}}}"""
        const val LATER_MESSAGE = """{"jsonrpc":"2.0","method":"session/update","params":{"text":"list"}}"""
    }
}
