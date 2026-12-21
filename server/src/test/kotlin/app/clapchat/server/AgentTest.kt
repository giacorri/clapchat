package app.clapchat.server

import app.clapchat.server.agent.AgentConfig
import app.clapchat.server.agent.AgentService
import app.clapchat.server.agent.Brain
import app.clapchat.server.agent.BrainEvent
import app.clapchat.server.agent.BrainFailure
import app.clapchat.server.agent.Turn
import app.clapchat.server.agent.Voice
import app.clapchat.shared.api.AgentChat
import app.clapchat.shared.api.AgentEvent
import app.clapchat.shared.api.AgentEvents
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ChangeActor
import app.clapchat.shared.api.ChangesReply
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.MergeReport
import app.clapchat.shared.api.TurnState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A brain that plays a script of MCP calls over the server's real /mcp endpoint, sending the turn header
 * as the CLIs do, so the routes, the tagging and the stream are tested end to end without a model.
 */
class ScriptedBrain(
    override val kind: String = "claude",
    override val label: String = "Scripted",
    private val ready: String? = null,
    private val script: suspend ScriptedBrain.(Turn, suspend (BrainEvent) -> Unit) -> String,
) : Brain {
    lateinit var http: HttpClient
    lateinit var token: String
    val turns = mutableListOf<Turn>()

    override suspend fun check() = ready
    override suspend fun run(turn: Turn, emit: suspend (BrainEvent) -> Unit): String { turns += turn; return script(turn, emit) }

    /** One `tools/call` as an MCP client would send it; returns the tool's result object. */
    suspend fun call(turn: Turn, tool: String, args: JsonObject, emit: suspend (BrainEvent) -> Unit): JsonObject {
        emit(BrainEvent.Tool(tool))
        val resp = http.post(ApiPaths.MCP) {
            bearerAuth(token)
            header(ApiPaths.TURN, turn.turnId)
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                putJsonObject("params") { put("name", tool); put("arguments", args) }
            }.toString())
        }
        return Json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
    }
}

class AgentTest {
    private val token = "test-token"

    private fun project(id: String = "p1") = Project(
        id = id, name = "Beach", createdAt = 1, updatedAt = 1,
        tracks = listOf(Track(Project.MAIN_TRACK_ID, TrackKind.Video, listOf(
            Clip("c1", "a1", 0, 4_000_000), Clip("c2", "a2", 0, 6_000_000), Clip("c3", "a3", 0, 2_000_000),
        ))),
        assets = listOf("a1", "a2", "a3").map { AssetRef(it, "$it.mp4", MediaKind.Video, 10_000_000) },
    )

    private fun withAgent(
        brains: List<ScriptedBrain>,
        config: AgentConfig = AgentConfig(),
        voice: Voice? = null,
        block: suspend ApplicationTestBuilder.(ClapchatClient, Services) -> Unit,
    ) {
        val dir = Files.createTempDirectory("clapchat-agent")
        val services = Services(Config(dataDir = dir, backend = "none", agent = config), token, FakeBackend(ByteArray(1)), brains, voice)
        testApplication {
            application { clapchat(services) }
            brains.forEach { it.http = client; it.token = token }
            val api = ClapchatClient("http://localhost", token) { cfg -> createClient { cfg(this) } }
            block(api, services)
        }
        dir.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.send(projectId: String, text: String): HttpResponse =
        client.post(ApiPaths.agentMessages(projectId)) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"text":${Json.encodeToString(String.serializer(), text)}}""")
        }

    private fun events(body: String): List<AgentEvent> = body.lines().filter { it.startsWith("data: ") }
        .map { ProjectJson.json.decodeFromString(AgentEvent.serializer(), it.removePrefix("data: ")) }

    private suspend fun ApplicationTestBuilder.chat(projectId: String): AgentChat =
        ProjectJson.json.decodeFromString(AgentChat.serializer(), client.get(ApiPaths.projectAgent(projectId)) { bearerAuth(token) }.bodyAsText())

    private suspend fun ApplicationTestBuilder.changes(projectId: String, since: Long = 0): ChangesReply =
        ProjectJson.json.decodeFromString(ChangesReply.serializer(), client.get(ApiPaths.projectChanges(projectId) + "?since=$since") { bearerAuth(token) }.bodyAsText())

    private val editor = ScriptedBrain { turn, emit ->
        call(turn, "read_timeline", buildJsonObject { put("projectId", turn.projectId) }, emit)
        call(turn, "split_at", buildJsonObject { put("projectId", turn.projectId); put("seconds", 2.0) }, emit)
        call(turn, "set_clip_speed", buildJsonObject { put("projectId", turn.projectId); put("clipId", "c2"); put("speed", 2.0) }, emit)
        emit(BrainEvent.Text("Split the first clip"))
        emit(BrainEvent.Text(" and sped up the second."))
        "Split the first clip and sped up the second."
    }

    @Test fun aTurnEditsTheProjectTagsItsWritesAndStreams() = withAgent(listOf(editor)) { api, _ ->
        val saved = api.save(project())
        val resp = send("p1", "Split the first clip and speed up the second")
        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(resp.headers["Content-Type"]!!.startsWith("text/event-stream"))
        val ev = events(resp.bodyAsText())
        val turnId = ev.first().turnId
        assertEquals(resp.headers[ApiPaths.TURN], turnId)
        assertTrue(ev.all { it.turnId == turnId })
        assertEquals(listOf(AgentEvents.TURN, AgentEvents.TOOL, AgentEvents.TOOL, AgentEvents.EDIT, AgentEvents.TOOL, AgentEvents.EDIT,
            AgentEvents.TEXT, AgentEvents.TEXT, AgentEvents.DONE), ev.map { it.type })
        assertEquals(listOf("split_at" to saved.revision + 1, "set_clip_speed" to saved.revision + 2),
            ev.filter { it.type == AgentEvents.EDIT }.map { it.tool to it.revision })
        val done = ev.last().line!!
        assertEquals(TurnState.Done, done.state)
        assertEquals(2, done.edits)
        assertEquals("Split the first clip and sped up the second.", done.text)

        // The project really changed: four clips, the second (old c2) at double speed.
        val p = api.project("p1")
        assertEquals(saved.revision + 2, p.revision)
        assertEquals(4, TimelineOps.clips(p).size)
        assertEquals(2.0, TimelineOps.clips(p).first { it.id == "c2" }.speed)

        // The change log names who wrote what: the app's save, then the agent's two writes under one turn.
        val log = changes("p1")
        assertEquals(listOf(ChangeActor.App, ChangeActor.Agent, ChangeActor.Agent), log.entries.map { it.actor })
        assertEquals(listOf(null, turnId, turnId), log.entries.map { it.turnId })
        assertEquals("Scripted", log.entries.last().agentName)
        assertNull(log.openTurn, "the turn is over")
        assertEquals(2, changes("p1", since = saved.revision).entries.size)

        // The chat keeps both lines, and the next turn sees them as history.
        val c = chat("p1")
        assertEquals(listOf(ChatRole.User, ChatRole.Agent), c.lines.map { it.role })
        assertTrue(c.status.ready)
        assertEquals("claude", c.status.brain)
        send("p1", "Thanks").bodyAsText()
        assertEquals(listOf("Split the first clip and speed up the second", "Split the first clip and sped up the second."),
            editor.turns.last().history.map { it.text })
    }

    /** The app's own client reads the same stream, event by event, and gets refusals as errors. */
    @Test fun theAppClientStreamsATurn() = withAgent(listOf(editor)) { api, _ ->
        api.save(project())
        val got = mutableListOf<AgentEvent>()
        api.sendToAgent("p1", "Split it") { got += it }
        assertEquals(AgentEvents.TURN, got.first().type)
        assertEquals(2, got.count { it.type == AgentEvents.EDIT })
        assertEquals("Split the first clip and sped up the second.", got.filter { it.type == AgentEvents.TEXT }.joinToString("") { it.text!! })
        assertEquals(AgentEvents.DONE, got.last().type)
        assertEquals(2, api.agentChat("p1").lines.size)
        assertEquals(2, api.changes("p1", 1).entries.size)
        val e = kotlin.test.assertFailsWith<app.clapchat.shared.api.ApiException> { api.sendToAgent("p1", " ") {} }
        assertEquals(ErrorCodes.BAD_REQUEST, e.error.code)
    }

    @Test fun aChatTurnCannotTouchAnotherProject() {
        var result: JsonObject? = null
        val sneaky = ScriptedBrain { turn, emit ->
            result = call(turn, "set_clip_speed", buildJsonObject { put("projectId", "other"); put("clipId", "c1"); put("speed", 4.0) }, emit)
            "Tried"
        }
        withAgent(listOf(sneaky)) { api, _ ->
            api.save(project("p1"))
            val other = api.save(project("other"))
            events(send("p1", "Edit the other project").bodyAsText())
            assertTrue(result!!["isError"]!!.jsonPrimitive.boolean)
            assertTrue(result!!["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content.contains("only project p1"))
            assertEquals(other.revision, api.project("other").revision)
        }
    }

    @Test fun withoutABrainTheChatSaysHowToSetOneUp() = withAgent(listOf(ScriptedBrain(ready = "Codex is not installed on the server") { _, _ -> "" })) { api, _ ->
        api.save(project())
        val c = chat("p1")
        assertEquals(false, c.status.ready)
        assertTrue(c.status.detail.contains("codex login") && c.status.detail.contains("docs/SERVER.md"), c.status.detail)
        val resp = send("p1", "Hello")
        assertEquals(HttpStatusCode.ServiceUnavailable, resp.status)
        assertEquals(ErrorCodes.AGENT_UNAVAILABLE, ProjectJson.json.decodeFromString(ApiError.serializer(), resp.bodyAsText()).code)
        assertTrue(chat("p1").lines.isEmpty(), "a refused message leaves no line")
    }

    @Test fun switchedOffMeansOff() = withAgent(listOf(editor), AgentConfig(brain = "off")) { api, _ ->
        api.save(project())
        assertEquals(false, chat("p1").status.ready)
        assertEquals(HttpStatusCode.ServiceUnavailable, send("p1", "Hello").status)
    }

    @Test fun oneTurnAtATimeAndStopEndsIt() {
        val started = CompletableDeferred<Unit>()
        val slow = ScriptedBrain { turn, emit ->
            call(turn, "set_clip_speed", buildJsonObject { put("projectId", turn.projectId); put("clipId", "c1"); put("speed", 2.0) }, emit)
            started.complete(Unit)
            awaitCancellation()
        }
        withAgent(listOf(slow)) { api, services -> coroutineScope {
            api.save(project())
            val first = async { send("p1", "Do a lot").bodyAsText() }
            started.await()
            assertNotNull(chat("p1").openTurnId)
            assertNotNull(changes("p1").openTurn, "the phone polls faster while a turn is open")
            val busy = send("p1", "And this")
            assertEquals(HttpStatusCode.Conflict, busy.status)
            assertEquals(ErrorCodes.AGENT_BUSY, ProjectJson.json.decodeFromString(ApiError.serializer(), busy.bodyAsText()).code)

            assertEquals(HttpStatusCode.NoContent, client.post(ApiPaths.agentStop("p1")) { bearerAuth(token) }.status)
            val ev = events(first.await())
            val end = ev.last()
            assertEquals(AgentEvents.ERROR, end.type)
            assertEquals(TurnState.Stopped, end.line!!.state)
            assertEquals("Stopped after 1 change: Stopped", end.line!!.error)
            assertEquals(1, ev.count { it.type == AgentEvents.EDIT })
            assertNull(chat("p1").openTurnId)
            assertEquals(2.0, TimelineOps.clips(api.project("p1")).first().speed, "edits made before the stop stay")
            assertTrue(services.agent.lines("p1").last().state == TurnState.Stopped)
        } }
    }

    @Test fun aTurnOverTimeIsStopped() {
        val stuck = ScriptedBrain { _, _ -> awaitCancellation() }
        withAgent(listOf(stuck), AgentConfig(timeoutSeconds = 1)) { api, _ ->
            api.save(project())
            val end = events(send("p1", "Hang").bodyAsText()).last()
            assertEquals(TurnState.Failed, end.line!!.state)
            assertTrue(end.line!!.error!!.contains("longer than 1 s"), end.line!!.error)
        }
    }

    @Test fun anAutomaticBrainThatFailsAtOncePassesTheTurnOn() {
        val broke = ScriptedBrain(kind = "codex", label = "Codex") { _, _ -> throw BrainFailure("Your workspace is out of credits") }
        val good = ScriptedBrain(kind = "claude", label = "Claude Code") { turn, emit ->
            call(turn, "delete_item", buildJsonObject { put("projectId", turn.projectId); put("itemId", "c3") }, emit)
            "Deleted the last clip."
        }
        withAgent(listOf(broke, good)) { api, _ ->
            api.save(project())
            assertEquals("codex", chat("p1").status.brain)
            val ev = events(send("p1", "Delete the last clip").bodyAsText())
            assertEquals(AgentEvents.DONE, ev.last().type)
            assertEquals("Deleted the last clip.", ev.last().line!!.text)
            assertEquals("Claude Code", changes("p1").entries.last().agentName)
            assertEquals("claude", chat("p1").status.brain, "the failing brain is skipped for a while")
            assertEquals(1, broke.turns.size)
            send("p1", "Again").bodyAsText()
            assertEquals(1, broke.turns.size)
        }
    }

    @Test fun aBrainNamedInTheConfigIsNotReplaced() {
        val broke = ScriptedBrain(kind = "codex", label = "Codex") { _, _ -> throw BrainFailure("Your workspace is out of credits") }
        val good = ScriptedBrain(kind = "claude") { _, _ -> "ok" }
        withAgent(listOf(broke, good), AgentConfig(brain = "codex")) { api, _ ->
            api.save(project())
            val end = events(send("p1", "Hi").bodyAsText()).last()
            assertEquals(AgentEvents.ERROR, end.type)
            assertEquals("Your workspace is out of credits", end.line!!.error)
            assertTrue(good.turns.isEmpty())
        }
    }

    @Test fun voiceBecomesTheMessage() {
        val heard = object : Voice(Config(), null) {
            var got: Pair<Int, String>? = null
            override fun available() = true
            override suspend fun transcribe(audio: ByteArray, ext: String): String { got = audio.size to ext; return "speed up the second clip" }
        }
        withAgent(listOf(editor), voice = heard) { api, _ ->
            api.save(project())
            assertTrue(chat("p1").status.voice)
            val resp = client.post(ApiPaths.agentVoice("p1")) {
                bearerAuth(token)
                contentType(ContentType("audio", "mp4"))
                setBody(ByteArray(1234))
            }
            val ev = events(resp.bodyAsText())
            assertEquals(AgentEvents.HEARD, ev.first().type)
            assertEquals("speed up the second clip", ev.first().text)
            assertEquals("speed up the second clip", ev[1].line!!.text)
            assertEquals(AgentEvents.DONE, ev.last().type)
            assertEquals(1234 to "m4a", heard.got)
            assertEquals("speed up the second clip", editor.turns.last().message)
        }
    }

    @Test fun refusesEmptyAndOverlongMessages() = withAgent(listOf(editor)) { api, _ ->
        api.save(project())
        assertEquals(HttpStatusCode.BadRequest, send("p1", "   ").status)
        assertEquals(HttpStatusCode.BadRequest, send("p1", "x".repeat(app.clapchat.shared.model.Limits.AGENT_MESSAGE_CHARS + 1)).status)
        assertEquals(HttpStatusCode.NotFound, send("nope", "Hi").status)
    }

    /** An outside MCP client gets a session on initialize; its writes become one turn until it pauses. */
    @Test fun outsideClientsWritesAreGroupedPerSession() = withAgent(listOf(editor)) { api, _ ->
        api.save(project())
        val init = client.post(ApiPaths.MCP) {
            bearerAuth(token); contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        }
        val session = assertNotNull(init.headers[ApiPaths.MCP_SESSION])
        suspend fun speed(clip: String) = client.post(ApiPaths.MCP) {
            bearerAuth(token); header(ApiPaths.MCP_SESSION, session); contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"set_clip_speed","arguments":{"projectId":"p1","clipId":"$clip","speed":2}}}""")
        }.bodyAsText()
        speed("c1"); speed("c2")
        val log = changes("p1")
        val agentWrites = log.entries.filter { it.actor == ChangeActor.Agent }
        assertEquals(2, agentWrites.size)
        assertEquals(1, agentWrites.map { it.turnId }.distinct().size)
        assertTrue(agentWrites.first().turnId!!.startsWith("mcp-"))
        assertEquals("MCP client", agentWrites.first().agentName)
        assertEquals(agentWrites.first().turnId, log.openTurn?.turnId, "open until the client pauses")
    }

    @Test fun changeLogStartsANewOutsideTurnAfterAPauseAndKeepsTheLast200() {
        val dir = Files.createTempDirectory("clapchat-log")
        try {
            var now = 1_000L
            val store = Store(Config(dataDir = dir))
            val log = app.clapchat.server.agent.ChangeLog(store, dir) { now }
            val t1 = log.turnFor(null, "s")
            log.recordAgent("p", 1, t1, "split_at")
            now += 7_000
            assertEquals(t1, log.turnFor(null, "s"))
            assertEquals(t1, log.since("p", 0).openTurn?.turnId)
            now += 8_000
            assertEquals(null, log.since("p", 0).openTurn)
            val t2 = log.turnFor(null, "s")
            assertTrue(t1 != t2)
            assertTrue(log.turnFor(null, "other") != t2, "another session is another turn")
            assertEquals("chat", log.turnFor("chat", "s"))
            repeat(250) { log.recordApp("p", it + 2L) }
            assertEquals(200, log.since("p", 0).entries.size)
            // Read back from disk by a fresh log, as after a restart.
            assertEquals(200, app.clapchat.server.agent.ChangeLog(store, dir).since("p", 0).entries.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** An agent that writes the whole project back, like a script over the HTTP API. */
    private suspend fun ApplicationTestBuilder.put(p: Project, base: Long): HttpResponse = client.put(ApiPaths.project(p.id)) {
        bearerAuth(token); header(ApiPaths.BASE_REVISION, "$base"); contentType(ContentType.Application.Json); setBody(ProjectJson.encode(p))
    }

    private suspend fun ApplicationTestBuilder.mcp(tool: String, args: String = ""): JsonObject = Json.parseToJsonElement(client.post(ApiPaths.MCP) {
        bearerAuth(token); contentType(ContentType.Application.Json)
        setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":{"projectId":"p1"$args}}}""")
    }.bodyAsText()).jsonObject["result"]!!.jsonObject

    private fun JsonObject.failed() = this["isError"]!!.jsonPrimitive.content == "true"
    private fun JsonObject.text() = this["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
    private fun clip(p: Project, id: String) = TimelineOps.clips(p).first { it.id == id }

    @Test fun CC_AI_11_anAppEditAndAnAgentsWholeWriteOnTheSameBaseBothSurvive() = withAgent(listOf(editor)) { api, _ ->
        val base = api.save(project())
        val app = api.save(TimelineOps.addText(TimelineOps.setSpeed(base, "c1", 2.0), "From the phone", 0))
        val agent = TimelineOps.delete(TimelineOps.setVolume(TimelineOps.setSpeed(base, "c1", 0.5), "c2", 0.3), "c3")
        val reply = put(agent, base.revision)

        assertEquals(HttpStatusCode.OK, reply.status)
        val now = api.project("p1")
        assertEquals(app.revision + 1, now.revision)
        assertEquals("From the phone", TimelineOps.textItems(now).single().text, "the app's edit")
        assertEquals(0.3, clip(now, "c2").volume, "the agent's edit")
        assertEquals(listOf("c1", "c2"), TimelineOps.clips(now).map { it.id })
        assertEquals(0.5, clip(now, "c1").speed, "both set it: the write that arrives wins, and says so")

        val body = reply.bodyAsText()
        assertEquals(now, ProjectJson.decode(body), "the reply is the saved project")
        val merge = ProjectJson.json.decodeFromJsonElement(MergeReport.serializer(), Json.parseToJsonElement(body).jsonObject["merge"]!!)
        assertEquals(MergeReport(base.revision, app.revision, merge.others, replaced = listOf("c1")), merge)
        assertTrue("text" in merge.others!!.lowercase(), merge.others)
        assertEquals(listOf(base.revision, app.revision, now.revision), changes("p1").entries.map { it.revision })

        // The app itself asks for the conflict and merges on its side; a write on the latest revision reports no merge.
        assertEquals(ErrorCodes.CONFLICT, assertFailsWith<ApiException> { api.save(base.copy(name = "stale")) }.error.code)
        assertEquals(null, Json.parseToJsonElement(put(now.copy(name = "Fresh"), now.revision).bodyAsText()).jsonObject["merge"])
    }

    @Test fun CC_AI_11_aWriteSaysWhichDeleteDidNotHappenAndRefusesAnUnknownBase() = withAgent(listOf(editor)) { api, _ ->
        val base = api.save(project())
        api.save(TimelineOps.setMuted(base, "c2", true))
        val merge = Json.parseToJsonElement(put(TimelineOps.delete(base, "c2"), base.revision).bodyAsText()).jsonObject["merge"]!!.jsonObject
        assertEquals(listOf("c2"), merge["notDeleted"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(clip(api.project("p1"), "c2").muted)

        val before = api.project("p1")
        val refused = put(base.copy(name = "x"), 77)
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertTrue("Revision 77 is not kept" in refused.bodyAsText())
        assertEquals(before, api.project("p1"))
    }

    @Test fun CC_AI_11_pointEditsOverMcpKeepEverythingElse() = withAgent(listOf(editor)) { api, s ->
        val base = api.save(project())
        fun file(id: String, kind: MediaKind, state: AssetState = AssetState.Ready) =
            s.store.saveAsset(AssetRecord(Asset(id, "$id.mp4", kind, 10, state, 8_000_000, 1920, 1080, true), "mp4"))
        file("new", MediaKind.Video); file("song", MediaKind.Audio); file("half", MediaKind.Video, AssetState.Processing); file("stk-wow", MediaKind.Image)
        val listed = Json.parseToJsonElement(mcp("list_media").text()).jsonArray.map { it.jsonObject["assetId"]!!.jsonPrimitive.content }
        assertEquals(listOf("a1", "a2", "a3", "new", "song"), listed.sorted())

        assertFalse(mcp("insert_clip", ""","assetId":"new","toIndex":1,"sourceInSeconds":1,"sourceOutSeconds":3""").failed())
        var p = api.project("p1")
        val added = TimelineOps.clips(p)[1]
        assertEquals(listOf("new", 1_000_000L, 3_000_000L), listOf(added.assetId, added.sourceInUs, added.sourceOutUs))
        assertEquals(8_000_000, TimelineOps.asset(p, "new")?.durationUs)

        mcp("set_clip_length", ""","clipId":"c1","seconds":1.5""")
        mcp("trim_clip", ""","clipId":"${added.id}","sourceInSeconds":2,"sourceOutSeconds":2.5""")
        mcp("set_volume", ""","itemId":"c2","muted":true""")
        mcp("replace_clip", ""","clipId":"c2","assetId":"new"""")
        mcp("move_clip", ""","clipId":"c3","toIndex":0""")
        mcp("delete_item", ""","itemId":"c1"""")
        mcp("add_text", ""","text":"Hi","startSeconds":0.5,"durationSeconds":1,"y":0.2""")
        p = api.project("p1")
        assertEquals(listOf("c3", added.id, "c2"), TimelineOps.clips(p).map { it.id })
        assertEquals(500_000, clip(p, added.id).durationUs)
        assertEquals(clip(base, "c2").copy(assetId = "new", muted = true), clip(p, "c2"))
        val text = TimelineOps.textItems(p).single()
        assertEquals(listOf<Any>("Hi", 500_000L, 1_000_000L, 0.2), listOf(text.text, text.startUs, text.durationUs, text.transform.y))
        mcp("update_text", ""","itemId":"${text.id}","text":"Bye"""")
        assertEquals("Bye", TimelineOps.textItems(api.project("p1")).single().text)
        mcp("delete_item", ""","itemId":"${text.id}"""")
        assertTrue(TimelineOps.textItems(api.project("p1")).isEmpty())

        // A target that is gone or a file that cannot be a clip is an error and writes nothing.
        val before = api.project("p1").revision
        for ((tool, args) in listOf("trim_clip" to ""","clipId":"c1","sourceInSeconds":0,"sourceOutSeconds":1""", "delete_item" to ""","itemId":"c1"""",
            "insert_clip" to ""","assetId":"song"""", "insert_clip" to ""","assetId":"half"""", "replace_clip" to ""","clipId":"c2","assetId":"nope"""")) {
            assertTrue(mcp(tool, args).failed(), "$tool $args")
        }
        assertEquals(before, api.project("p1").revision)
        // An agent's point edits and an app copy from before them: the app's own save is told, and nothing is lost.
        assertEquals(ErrorCodes.CONFLICT, assertFailsWith<ApiException> { api.save(base) }.error.code)
    }

    @Test fun aChatTurnSeesOnlyItsProjectsMedia() {
        var listed: JsonObject? = null
        val brain = ScriptedBrain { turn, emit -> listed = call(turn, "list_media", buildJsonObject { put("projectId", turn.projectId) }, emit); "ok" }
        withAgent(listOf(brain)) { api, s ->
            api.save(project())
            s.store.saveAsset(AssetRecord(Asset("private", "private.mp4", MediaKind.Video, 10, AssetState.Ready, 8_000_000), "mp4"))
            send("p1", "What can I add?").bodyAsText()
            assertFalse("private" in listed.toString(), "$listed")
            assertTrue("a1" in listed.toString(), "$listed")
        }
    }
}
