package app.clapchat.server.tools

import app.clapchat.server.Advance
import app.clapchat.server.Machine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A tool step failed; [message] is shown to the user as is. */
class ToolException(message: String, val code: String = app.clapchat.shared.api.ErrorCodes.TOOL_FAILED) : Exception(message)

class ProcResult(val stdout: String, val stderr: String)

/** Runs external programs (ffmpeg, Python) at low priority, streaming their output lines. */
class Proc(private val config: ToolsConfig) {
    private val log = LoggerFactory.getLogger(Proc::class.java)
    private val niceAvailable by lazy {
        runCatching { ProcessBuilder("nice", "-n", "0", "true").start().waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)
    }

    /**
     * Runs [cmd]; [onStdout] and [onStderr] see every line as it comes. A non-zero exit throws
     * [ToolException] with [failure] (or the last stderr line); cancelling the coroutine kills the process. It may run as long
     * as it moves ([Advance]); [timeoutS] is for a quick question that must not keep anyone waiting.
     */
    suspend fun run(
        cmd: List<String>,
        timeoutS: Long? = null,
        failure: String? = null,
        onStdout: (String) -> Unit = {},
        onStderr: (String) -> Unit = {},
    ): ProcResult = runInterruptible(Dispatchers.IO) {
        val full = if (config.nice != null && niceAvailable) listOf("nice", "-n", config.nice.toString()) + cmd else cmd
        log.debug("run {}", full.joinToString(" "))
        val p = ProcessBuilder(full).start()
        val advance = Advance(config.stallSeconds * 1000, p.toHandle())
        val out = StringBuilder()
        val err = StringBuilder()
        val errReader = thread(isDaemon = true) {
            p.errorStream.bufferedReader().forEachLine { line ->
                synchronized(err) { if (err.length < 64_000) err.appendLine(line) }
                advance.line(line)
                onStderr(line)
            }
        }
        // Output is read beside, and this thread waits for the process: a blocked read ignores a stop, waitFor does not.
        val outReader = thread(isDaemon = true) {
            p.inputStream.bufferedReader().forEachLine { line -> synchronized(out) { out.appendLine(line) }; advance.line(line); onStdout(line) }
        }
        try {
            val name = cmd.first().substringAfterLast('/')
            if (timeoutS != null) {
                if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) throw ToolException("$name took longer than $timeoutS s")
            } else while (!p.waitFor(CHECK_MS, TimeUnit.MILLISECONDS)) if (advance.stalled()) {
                log.warn("{} stopped: nothing moved for {} s", full.joinToString(" "), config.stallSeconds)
                throw ToolException("The server stopped this: nothing had moved for ${Advance.minutes(config.stallSeconds * 1000)}. If the original is on an external disk, check it and try again.")
            }
            outReader.join(5_000)
            errReader.join(5_000)
        } finally {
            if (p.isAlive) {
                p.descendants().forEach { it.destroyForcibly() }
                p.destroyForcibly()
            }
        }
        if (p.exitValue() != 0) {
            val last = synchronized(err) { err.lines().lastOrNull { it.isNotBlank() && !it.startsWith("PROGRESS") } }
            log.warn("{} failed ({}): {}", cmd.first(), p.exitValue(), synchronized(err) { err.toString().takeLast(2000) })
            if (synchronized(err) { Machine.saysDiskFull(err.toString()) }) throw ToolException(Machine.DISK_FULL)
            // 137 = killed with SIGKILL, in practice by the kernel's out-of-memory killer.
            if (p.exitValue() == 137) throw ToolException("The server ran out of memory. Try a shorter clip, or again when the server is less busy.")
            throw ToolException(failure ?: "${cmd.first().substringAfterLast('/')} failed: ${last ?: "exit ${p.exitValue()}"}")
        }
        ProcResult(synchronized(out) { out.toString() }, synchronized(err) { err.toString() })
    }

    private companion object { const val CHECK_MS = 1_000L }
}
