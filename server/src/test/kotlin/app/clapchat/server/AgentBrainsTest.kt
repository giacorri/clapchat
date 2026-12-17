package app.clapchat.server

import app.clapchat.server.agent.AgentConfig
import app.clapchat.server.agent.AgentPrompt
import app.clapchat.server.agent.ApiBrain
import app.clapchat.server.agent.BrainEvent
import app.clapchat.server.agent.BrainFailure
import app.clapchat.server.agent.ChangeLog
import app.clapchat.server.agent.ClaudeCli
import app.clapchat.server.agent.CliBrain
import app.clapchat.server.agent.CodexCli
import app.clapchat.server.agent.McpTarget
import app.clapchat.server.agent.TOKEN_ENV
import app.clapchat.server.agent.Turn
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentBrainsTest {
    private val turn = Turn("p1", "Beach", "turn-1", "Make it shorter",
        listOf(ChatLine("l1", ChatRole.User, "Hi", 1), ChatLine("l2", ChatRole.Agent, "Hello!", 2)))
    private val mcp = McpTarget("http://127.0.0.1:8790/mcp", "secret-token")
    private val work: Path = Path.of("/tmp/work")

    private fun valueAfter(cmd: List<String>, flag: String) = cmd[cmd.indexOf(flag) + 1]

    @Test fun codexRunsOnlyClapchatsToolsWithTheTurnHeader() {
        val cmd = CodexCli.command("/bin/codex", turn, mcp, AgentConfig(model = "gpt-test"), work)
        assertEquals(listOf("/bin/codex", "exec"), cmd.take(2))
        listOf("--json", "--ephemeral", "--skip-git-repo-check", "--ignore-user-config", "--ignore-rules").forEach { assertTrue(it in cmd, it) }
        assertEquals("read-only", valueAfter(cmd, "--sandbox"))
        assertEquals("/tmp/work", valueAfter(cmd, "--cd"))
        val disabled = cmd.indices.filter { cmd[it] == "--disable" }.map { cmd[it + 1] }
        assertTrue(listOf("shell_tool", "unified_exec", "apps", "plugins", "browser_use", "computer_use").all { it in disabled }, disabled.toString())
        val config = cmd.indices.filter { cmd[it] == "-c" }.map { cmd[it + 1] }
        assertTrue("mcp_servers.clapchat.url=\"http://127.0.0.1:8790/mcp\"" in config, config.toString())
        assertTrue("mcp_servers.clapchat.bearer_token_env_var=\"$TOKEN_ENV\"" in config)
        assertTrue("mcp_servers.clapchat.http_headers={ \"${ApiPaths.TURN}\" = \"turn-1\" }" in config)
        assertTrue("web_search=\"disabled\"" in config && "approval_policy=\"never\"" in config)
        assertEquals("gpt-test", valueAfter(cmd, "--model"))
        assertEquals("-", cmd.last(), "the prompt comes on stdin")
        assertTrue(cmd.none { "secret-token" in it }, "the token never shows in a process list")
        val stdin = CodexCli.stdin(turn)
        assertTrue(stdin.startsWith(AgentPrompt.system(turn)))
        assertTrue(stdin.endsWith("The user now says:\nMake it shorter"))
        assertTrue("User: Hi\nYou: Hello!" in stdin)
    }

    @Test fun claudeRunsOnlyClapchatsToolsWithTheTurnHeader() {
        val cmd = ClaudeCli.command("/bin/claude", turn, mcp, AgentConfig(maxTurns = 12), work)
        assertEquals(listOf("/bin/claude", "-p"), cmd.take(2))
        assertEquals("stream-json", valueAfter(cmd, "--output-format"))
        listOf("--verbose", "--include-partial-messages", "--no-session-persistence", "--strict-mcp-config").forEach { assertTrue(it in cmd, it) }
        assertEquals("", valueAfter(cmd, "--tools"), "no built-in tools")
        assertEquals("mcp__clapchat", valueAfter(cmd, "--allowedTools"))
        assertEquals("dontAsk", valueAfter(cmd, "--permission-mode"))
        assertEquals("", valueAfter(cmd, "--setting-sources"))
        assertEquals("12", valueAfter(cmd, "--max-turns"))
        assertEquals("sonnet", valueAfter(cmd, "--model"))
        assertEquals(AgentPrompt.system(turn), valueAfter(cmd, "--system-prompt"))
        val server = Json.parseToJsonElement(valueAfter(cmd, "--mcp-config")).jsonObject["mcpServers"]!!.jsonObject["clapchat"]!!.jsonObject
        assertEquals("http", server["type"]!!.jsonPrimitive.content)
        assertEquals(mcp.url, server["url"]!!.jsonPrimitive.content)
        val headers = server["headers"]!!.jsonObject
        assertEquals("Bearer \${$TOKEN_ENV}", headers["Authorization"]!!.jsonPrimitive.content)
        assertEquals("turn-1", headers[ApiPaths.TURN]!!.jsonPrimitive.content)
        assertTrue(cmd.none { "secret-token" in it })
        assertTrue(ClaudeCli.stdin(turn).endsWith("Make it shorter"))
    }

    @Test fun firstMessageIsSentAsIs() = assertEquals("Hi there", AgentPrompt.user(turn.copy(message = "Hi there", history = emptyList())))

    @Test fun readsCodexEvents() {
        val p = CodexCli.parser()
        val events = listOf(
            """{"type":"thread.started","thread_id":"x"}""",
            """{"type":"item.started","item":{"id":"i1","type":"mcp_tool_call","server":"clapchat","tool":"read_timeline","status":"in_progress"}}""",
            """{"type":"item.completed","item":{"id":"i2","type":"agent_message","text":"Shortened the clips."}}""",
            """{"type":"item.completed","item":{"id":"i3","type":"agent_message","text":"Anything else?"}}""",
            "not json",
            """{"type":"turn.completed","usage":{}}""",
        ).flatMap { p.line(it) }
        assertEquals(listOf<BrainEvent>(BrainEvent.Tool("read_timeline"), BrainEvent.Text("Shortened the clips."), BrainEvent.Text("\n\nAnything else?")), events)
        assertEquals("Shortened the clips.\n\nAnything else?", p.reply)
        assertNull(p.failure)

        val failed = CodexCli.parser()
        failed.line("""{"type":"error","message":"Your workspace is out of credits."}""")
        failed.line("""{"type":"turn.failed","error":{"message":"Your workspace is out of credits."}}""")
        assertEquals("Your workspace is out of credits.", failed.failure)
    }

    @Test fun readsClaudeEvents() {
        val p = ClaudeCli.parser()
        val events = listOf(
            """{"type":"system","subtype":"init"}""",
            """{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}}""",
            """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Let me look"}}}""",
            """{"type":"assistant","message":{"content":[{"type":"text","text":"Let me look"},{"type":"tool_use","id":"t","name":"mcp__clapchat__trim_clip","input":{}}]}}""",
            """{"type":"stream_event","event":{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{"}}}""",
            """{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}}""",
            """{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Trimmed."}}}""",
            """{"type":"result","subtype":"success","is_error":false,"result":"Trimmed."}""",
        ).flatMap { p.line(it) }
        assertEquals(listOf<BrainEvent>(BrainEvent.Text("Let me look"), BrainEvent.Tool("trim_clip"), BrainEvent.Text("\n\n"), BrainEvent.Text("Trimmed.")), events)
        assertEquals("Trimmed.", p.reply)
        assertNull(p.failure)

        val out = ClaudeCli.parser()
        out.line("""{"type":"result","subtype":"error_max_turns","is_error":true}""")
        assertEquals("The agent used all its steps for this message", out.failure)
        assertTrue(ClaudeCli.loggedIn(0, """{"loggedIn": true, "authMethod": "claude.ai"}"""))
        assertFalse(ClaudeCli.loggedIn(0, """{"loggedIn": false}"""))
        assertTrue(CodexCli.loggedIn(0, "Logged in using ChatGPT"))
        assertFalse(CodexCli.loggedIn(1, "Not logged in"))
    }

    private fun script(dir: Path, name: String, body: String): String {
        val f = dir.resolve(name)
        f.writeText("#!/bin/bash\n$body\n")
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwx------"))
        return f.toString()
    }

    /** A stand-in `claude` binary proves the process side: env token, prompt on stdin, streamed lines, exit codes. */
    @Test fun runsTheCliAsAChildProcess() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("clapchat-cli")
        try {
            val bin = script(dir, "claude", """
                if [ "$1" = auth ]; then echo '{"loggedIn": true}'; exit 0; fi
                prompt=$(cat)
                echo '{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"token='"${'$'}$TOKEN_ENV"'"}}}'
                echo '{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":" heard='"${'$'}prompt"'"}}}'
                echo '{"type":"result","subtype":"success","is_error":false,"result":"done"}'
            """.trimIndent())
            val brain = CliBrain(ClaudeCli, AgentConfig(searchPath = emptyList()), mcp, dir.resolve("work"), bin)
            assertNull(brain.check())
            val got = mutableListOf<BrainEvent>()
            val reply = brain.run(turn.copy(history = emptyList())) { got += it }
            assertEquals("done", reply)
            assertEquals(listOf<BrainEvent>(BrainEvent.Text("token=secret-token"), BrainEvent.Text(" heard=Make it shorter")), got)
            assertFalse(Files.exists(dir.resolve("work").resolve("turn-1")), "the turn's folder is removed")

            val failing = CliBrain(ClaudeCli, AgentConfig(searchPath = emptyList()), mcp, dir.resolve("work"),
                script(dir, "claude2", "echo 'Invalid API key' >&2; exit 3"))
            assertEquals("Invalid API key", assertFailsWith<BrainFailure> { failing.run(turn) {} }.message)

            val missing = CliBrain(CodexCli, AgentConfig(searchPath = listOf(dir.resolve("nowhere").toString())), mcp, dir.resolve("work"))
            assertEquals("Codex is not installed on the server", missing.check())
            val loggedOut = CliBrain(CodexCli, AgentConfig(searchPath = emptyList()), mcp, dir.resolve("work"), script(dir, "codex", "echo 'Not logged in'; exit 1"))
            assertTrue(loggedOut.check()!!.contains("codex login"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun cancellingATurnKillsTheCli() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("clapchat-cli")
        try {
            val pidFile = dir.resolve("pid")
            val bin = script(dir, "claude", "echo $$ > $pidFile; cat > /dev/null; sleep 60")
            val brain = CliBrain(ClaudeCli, AgentConfig(searchPath = emptyList()), mcp, dir.resolve("work"), bin)
            val job = launch { brain.run(turn) {} }
            withTimeout(10_000) { while (!Files.exists(pidFile) || Files.readString(pidFile).isBlank()) kotlinx.coroutines.delay(20) }
            val pid = Files.readString(pidFile).trim().toLong()
            val started = System.nanoTime()
            job.cancel()
            job.join()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000, "stopped promptly")
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the CLI is gone")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** With an API key the server runs the tool loop itself, through the same MCP tools and turn tagging. */
    @Test fun apiBrainLoopsOverClapchatsTools() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("clapchat-api")
        try {
            val store = Store(Config(dataDir = dir))
            store.saveProject(Project(id = "p1", name = "Beach", createdAt = 1, updatedAt = 1,
                tracks = listOf(Track(Project.MAIN_TRACK_ID, TrackKind.Video, listOf(Clip("c1", "a1", 0, 4_000_000))))), 0)
            val changes = ChangeLog(store, dir)
            changes.openChatTurn("turn-1", "p1", "Claude (API key)")
            val timeline = TimelineMcp(store, changes)
            val sent = mutableListOf<String>()
            val replies = ArrayDeque(listOf(
                """{"content":[{"type":"text","text":"Speeding it up."},{"type":"tool_use","id":"tu1","name":"set_clip_speed","input":{"projectId":"p1","clipId":"c1","speed":2}}],"stop_reason":"tool_use"}""",
                """{"content":[{"type":"text","text":"Done: 2× now."}],"stop_reason":"end_turn"}""",
            ))
            val http = HttpClient(MockEngine { req ->
                assertEquals("https://api.test/v1/messages", req.url.toString())
                assertEquals("k-123", req.headers["x-api-key"])
                assertEquals(ApiBrain.API_VERSION, req.headers["anthropic-version"])
                sent += (req.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
                respond(replies.removeFirst(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            })
            val brain = ApiBrain(AgentConfig(anthropicKey = "k-123", anthropicUrl = "https://api.test"), timeline, http)
            assertNull(brain.check())
            val got = mutableListOf<BrainEvent>()
            val reply = brain.run(turn) { got += it }
            assertEquals("Speeding it up.\n\nDone: 2× now.", reply)
            assertEquals(listOf<BrainEvent>(BrainEvent.Text("Speeding it up."), BrainEvent.Tool("set_clip_speed"), BrainEvent.Text("\n\nDone: 2× now.")), got)
            assertEquals(2.0, TimelineOps.clips(store.project("p1")!!).first().speed)
            assertEquals("turn-1", changes.since("p1", 0).entries.single().turnId)

            val first = Json.parseToJsonElement(sent[0]).jsonObject
            assertEquals(ApiBrain.DEFAULT_MODEL, first["model"]!!.jsonPrimitive.content)
            assertEquals(AgentPrompt.system(turn), first["system"]!!.jsonPrimitive.content)
            assertTrue(first["tools"]!!.jsonArray.any { it.jsonObject["name"]!!.jsonPrimitive.content == "trim_clip" && "input_schema" in it.jsonObject })
            val second = Json.parseToJsonElement(sent[1]).jsonObject["messages"]!!.jsonArray
            val result = second.last().jsonObject["content"]!!.jsonArray.single().jsonObject
            assertEquals("tool_result", result["type"]!!.jsonPrimitive.content)
            assertEquals("tu1", result["tool_use_id"]!!.jsonPrimitive.content)
            assertTrue(result["content"]!!.jsonPrimitive.content.contains("\"speed\":2.0"))

            assertEquals("ANTHROPIC_API_KEY is not set on the server", ApiBrain(AgentConfig(), timeline, http).check())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun mcpUrlFollowsTheListenAddress() {
        assertEquals("http://127.0.0.1:8790/mcp", AgentConfig().mcpUrl("0.0.0.0", 8790))
        assertEquals("http://192.168.1.76:8790/mcp", AgentConfig().mcpUrl("192.168.1.76", 8790))
        assertEquals("http://x/mcp", AgentConfig(mcpUrl = "http://x/mcp").mcpUrl("0.0.0.0", 1))
        val env = AgentConfig.fromEnv(mapOf("CLAPCHAT_AGENT" to "Claude", "CLAPCHAT_AGENT_TIMEOUT_SECONDS" to "90", "ANTHROPIC_API_KEY" to "k", "HOME" to "/home/u", "PATH" to "/a:/b"))
        assertEquals("claude", env.brain)
        assertEquals(90, env.timeoutSeconds)
        assertEquals("k", env.anthropicKey)
        assertEquals(listOf("/a", "/b", "/home/u/.local/bin"), env.searchPath.take(3))
    }
}
