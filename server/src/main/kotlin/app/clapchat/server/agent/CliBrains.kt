package app.clapchat.server.agent

import app.clapchat.shared.api.ApiPaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories

/** Environment variable that carries the server token to the CLI, so it never shows in a process list. */
const val TOKEN_ENV = "CLAPCHAT_AGENT_TOKEN"
const val MCP_SERVER_NAME = "clapchat"

/** What the agent run needs to reach Clapchat's MCP endpoint. */
data class McpTarget(val url: String, val token: String)

/** Reads a CLI's JSON lines into [BrainEvent]s, and keeps the final reply or failure. */
interface CliParser {
    fun line(line: String): List<BrainEvent>
    val reply: String?
    val failure: String?
}

/** How to run one coding-agent CLI non-interactively, with Clapchat's MCP server as its only tool. */
interface CliSpec {
    val kind: String
    val label: String
    /** Command that exits 0 when the CLI is logged in; [loggedIn] reads its output. */
    fun statusCommand(bin: String): List<String>
    fun loggedIn(exitCode: Int, output: String): Boolean
    val loginHint: String
    fun command(bin: String, turn: Turn, mcp: McpTarget, config: AgentConfig, workDir: Path): List<String>
    /** Sent on stdin: the prompt never goes on the command line. */
    fun stdin(turn: Turn): String
    fun parser(): CliParser
}

private val json = Json { ignoreUnknownKeys = true }
private fun JsonObject.str(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
private fun JsonObject.obj(k: String) = this[k] as? JsonObject

/** Codex CLI (`codex exec`), with the owner's ChatGPT login. Its shell, web and other built-in tools are off. */
object CodexCli : CliSpec {
    override val kind = "codex"
    override val label = "Codex"
    override val loginHint = "codex login"

    override fun statusCommand(bin: String) = listOf(bin, "login", "status")
    override fun loggedIn(exitCode: Int, output: String) = exitCode == 0 && output.contains("Logged in", ignoreCase = true)

    /** Built-in features switched off, so the MCP tools are all the agent has. */
    val disabled = listOf("shell_tool", "unified_exec", "apps", "plugins", "image_generation", "view_image", "browser_use",
        "in_app_browser", "computer_use", "multi_agent", "memories")

    override fun command(bin: String, turn: Turn, mcp: McpTarget, config: AgentConfig, workDir: Path): List<String> = buildList {
        add(bin); add("exec")
        addAll(listOf("--json", "--ephemeral", "--skip-git-repo-check", "--ignore-user-config", "--ignore-rules"))
        addAll(listOf("--sandbox", "read-only", "--cd", workDir.absolutePathString()))
        disabled.forEach { add("--disable"); add(it) }
        fun c(kv: String) { add("-c"); add(kv) }
        c("web_search=\"disabled\"")
        c("approval_policy=\"never\"")
        c("mcp_servers.$MCP_SERVER_NAME.url=${toml(mcp.url)}")
        c("mcp_servers.$MCP_SERVER_NAME.bearer_token_env_var=${toml(TOKEN_ENV)}")
        c("mcp_servers.$MCP_SERVER_NAME.http_headers={ ${toml(ApiPaths.TURN)} = ${toml(turn.turnId)} }")
        c("mcp_servers.$MCP_SERVER_NAME.default_tools_approval_mode=\"approve\"")
        c("mcp_servers.$MCP_SERVER_NAME.tool_timeout_sec=120")
        config.model?.let { add("--model"); add(it) }
        add("-")
    }

    /** Codex takes no separate system prompt in `exec`: the instructions lead the prompt. */
    override fun stdin(turn: Turn) = AgentPrompt.system(turn) + "\n\n---\n\n" + AgentPrompt.user(turn)

    override fun parser(): CliParser = object : CliParser {
        private val messages = mutableListOf<String>()
        override var failure: String? = null
        override val reply: String? get() = messages.takeIf { it.isNotEmpty() }?.joinToString("\n\n")

        override fun line(line: String): List<BrainEvent> {
            val o = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return emptyList()
            val item = o.obj("item")
            return when (o.str("type")) {
                "item.started" -> if (item?.str("type") == "mcp_tool_call") listOfNotNull(item.str("tool")?.let { BrainEvent.Tool(it) }) else emptyList()
                "item.completed" -> when (item?.str("type")) {
                    "agent_message" -> item.str("text")?.takeIf { it.isNotBlank() }?.let { t ->
                        val sep = if (messages.isEmpty()) "" else "\n\n"
                        messages += t
                        listOf(BrainEvent.Text(sep + t))
                    } ?: emptyList()
                    else -> emptyList()
                }
                "turn.failed" -> { failure = o.obj("error")?.str("message") ?: "Codex stopped"; emptyList() }
                "error" -> { failure = o.str("message") ?: failure; emptyList() }
                else -> emptyList()
            }
        }
    }

    private fun toml(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

/** Claude Code (`claude -p`), with the owner's Claude login. No built-in tools; only Clapchat's MCP server. */
object ClaudeCli : CliSpec {
    override val kind = "claude"
    override val label = "Claude Code"
    override val loginHint = "claude, then /login"

    override fun statusCommand(bin: String) = listOf(bin, "auth", "status")
    override fun loggedIn(exitCode: Int, output: String) = runCatching {
        json.parseToJsonElement(output.substring(output.indexOf('{'))).jsonObject["loggedIn"]?.jsonPrimitive?.booleanOrNull
    }.getOrNull() == true

    fun mcpConfig(turn: Turn, mcp: McpTarget): String = buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject(MCP_SERVER_NAME) {
                put("type", "http"); put("url", mcp.url)
                // Claude Code expands ${VAR} in headers: the token stays in the environment.
                putJsonObject("headers") { put("Authorization", "Bearer \${$TOKEN_ENV}"); put(ApiPaths.TURN, turn.turnId) }
            }
        }
    }.toString()

    override fun command(bin: String, turn: Turn, mcp: McpTarget, config: AgentConfig, workDir: Path): List<String> = buildList {
        add(bin); add("-p")
        addAll(listOf("--output-format", "stream-json", "--verbose", "--include-partial-messages", "--no-session-persistence"))
        addAll(listOf("--strict-mcp-config", "--mcp-config", mcpConfig(turn, mcp)))
        addAll(listOf("--tools", "", "--allowedTools", "mcp__$MCP_SERVER_NAME", "--permission-mode", "dontAsk"))
        addAll(listOf("--setting-sources", "", "--max-turns", config.maxTurns.toString()))
        addAll(listOf("--system-prompt", AgentPrompt.system(turn)))
        add("--model"); add(config.model ?: "sonnet")
    }

    override fun stdin(turn: Turn) = AgentPrompt.user(turn)

    override fun parser(): CliParser = object : CliParser {
        private val text = StringBuilder()
        private var result: String? = null
        override var failure: String? = null
        override val reply: String? get() = result?.takeIf { it.isNotBlank() } ?: text.toString().takeIf { it.isNotBlank() }

        override fun line(line: String): List<BrainEvent> {
            val o = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return emptyList()
            return when (o.str("type")) {
                "stream_event" -> {
                    val e = o.obj("event") ?: return emptyList()
                    when (e.str("type")) {
                        // A new text block after earlier text: keep the paragraphs apart.
                        "content_block_start" -> if (e.obj("content_block")?.str("type") == "text" && text.isNotEmpty()) emit("\n\n") else emptyList()
                        "content_block_delta" -> e.obj("delta")?.takeIf { it.str("type") == "text_delta" }?.str("text")?.let(::emit) ?: emptyList()
                        else -> emptyList()
                    }
                }
                "assistant" -> o.obj("message")?.get("content")?.jsonArray.orEmpty().mapNotNull { b ->
                    val block = b as? JsonObject ?: return@mapNotNull null
                    if (block.str("type") == "tool_use") block.str("name")?.let { BrainEvent.Tool(it.removePrefix("mcp__${MCP_SERVER_NAME}__")) } else null
                }
                "result" -> {
                    if (o["is_error"]?.jsonPrimitive?.booleanOrNull == true || o.str("subtype")?.startsWith("error") == true) {
                        failure = o.str("result")?.takeIf { it.isNotBlank() } ?: when (o.str("subtype")) {
                            "error_max_turns" -> "The agent used all its steps for this message"
                            else -> "Claude Code stopped (${o.str("subtype")})"
                        }
                    } else result = o.str("result")
                    emptyList()
                }
                else -> emptyList()
            }
        }

        private fun emit(s: String): List<BrainEvent> { text.append(s); return listOf(BrainEvent.Text(s)) }
    }
}

/** Runs a [CliSpec] as a child process of the server, in an empty working folder. */
class CliBrain(
    private val spec: CliSpec,
    private val config: AgentConfig,
    private val mcp: McpTarget,
    private val workRoot: Path,
    private val explicitPath: String? = null,
) : Brain {
    private val log = LoggerFactory.getLogger(CliBrain::class.java)
    override val kind get() = spec.kind
    override val label get() = spec.label

    /** The CLI's absolute path, or null when it is not installed. */
    fun binary(): String? = explicitPath?.takeIf { File(it).canExecute() }
        ?: config.searchPath.asSequence().map { File(it, spec.kind) }.firstOrNull { it.isFile && it.canExecute() }?.absolutePath

    override suspend fun check(): String? {
        val bin = binary() ?: return "${spec.label} is not installed on the server"
        val (code, out) = withContext(Dispatchers.IO) {
            runCatching {
                val p = process(spec.statusCommand(bin)).redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); -1 to text } else p.exitValue() to text
            }.getOrElse { -1 to (it.message ?: "") }
        }
        return if (spec.loggedIn(code, out)) null else "${spec.label} is installed but not logged in: run `${spec.loginHint}` once on the server"
    }

    override suspend fun run(turn: Turn, emit: suspend (BrainEvent) -> Unit): String = coroutineScope {
        val bin = binary() ?: throw BrainFailure("${spec.label} is not installed on the server")
        val work = workRoot.resolve(turn.turnId).createDirectories()
        val parser = spec.parser()
        val p = process(spec.command(bin, turn, mcp, config, work)).directory(work.toFile()).start()
        // Cancelling the turn (stop, timeout) kills the CLI, which also ends the read loop below.
        val killer = launch { try { awaitCancellation() } finally { kill(p) } }
        val err = StringBuilder()
        val errReader = Thread { p.errorStream.bufferedReader().forEachLine { synchronized(err) { if (err.length < 16_000) err.appendLine(it) } } }.apply { isDaemon = true; start() }
        try {
            withContext(Dispatchers.IO) {
                // A CLI that exits at once (bad login, bad flag) closes its stdin: its stderr says why, not this write.
                runCatching { p.outputStream.bufferedWriter().use { it.write(spec.stdin(turn)) } }
                p.inputStream.bufferedReader().useLines { lines ->
                    for (l in lines) {
                        ensureActive()
                        parser.line(l).forEach { emit(it) }
                    }
                }
                p.waitFor()
                errReader.join(2_000)
            }
        } finally {
            killer.cancel()
            work.toFile().deleteRecursively()
        }
        val reply = parser.reply
        if (parser.failure != null || p.exitValue() != 0 && reply == null) {
            val why = parser.failure ?: synchronized(err) { err.lines().lastOrNull { it.isNotBlank() } } ?: "exit ${p.exitValue()}"
            log.warn("{} failed ({}): {}", spec.kind, p.exitValue(), synchronized(err) { err.toString().takeLast(2_000) })
            throw BrainFailure(why)
        }
        reply ?: ""
    }

    private fun process(cmd: List<String>): ProcessBuilder = ProcessBuilder(cmd).also { pb ->
        val env = pb.environment()
        env[TOKEN_ENV] = mcp.token
        // npm-installed CLIs need node next to them; a service's PATH is often bare.
        val dirs = listOfNotNull(File(cmd.first()).parent) + config.searchPath
        env["PATH"] = (dirs + (env["PATH"]?.split(File.pathSeparatorChar) ?: emptyList())).distinct().joinToString(File.pathSeparator)
    }

    private fun kill(p: Process) {
        if (!p.isAlive) return
        p.descendants().forEach { it.destroyForcibly() }
        p.destroyForcibly()
    }
}
