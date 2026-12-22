package app.clapchat.app.testing

import app.clapchat.app.LocalMedia
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.BackendStatus
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ProjectSummary
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.ToolKind
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.KSerializer
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer

/**
 * The companion server's API in memory, enough for the app: projects with revisions, assets that are
 * ready at once, exports that finish on the second poll, and tools whose result the test supplies.
 */
class FakeServer(
    val tools: List<ToolKind> = emptyList(),
    val holdsSubject: Boolean = false,
    val keepsStill: Boolean = false,
    var maxExportShortSide: Int? = null,
) {
    companion object { const val URL = "http://clapchat.test:8790" }

    val projects = mutableMapOf<String, Project>()
    /** The server refuses to delete projects, as when it is in trouble. */
    var deleteDown = false
    val assets = mutableMapOf<String, Asset>()
    val exportRequests = mutableListOf<ExportRequest>()
    val toolRequests = mutableListOf<ToolRequest>()
    /** What a tool returns for a request; unset tools fail. */
    var toolResult: (ToolRequest, Project) -> ToolResult? = { _, _ -> null }
    /** Tools stay at work, at 40%, until [finishTools]: for progress, Stop and editing while the server works. */
    var holdTools = false
    /** Tool jobs the app stopped. */
    val cancelledTools = mutableListOf<String>()
    fun finishTools() { holdTools = false }
    /** The bytes every export "renders". */
    val exportBytes = ByteArray(64 * 1024) { (it % 251).toByte() }

    // --- the agent chat
    var agentStatus = app.clapchat.shared.api.AgentStatus("claude", true, "Scripted edits for you on the server.", voice = true)
    val agentLines = mutableMapOf<String, MutableList<app.clapchat.shared.api.ChatLine>>()
    val agentMessages = mutableListOf<String>()
    val voiceUploads = mutableListOf<Pair<Int, String>>()
    /** What a voice message "says". */
    var heard = "make it shorter"
    /** A refusal for the next message (status, error), e.g. the agent is busy. */
    var agentRefusal: Pair<HttpStatusCode, app.clapchat.shared.api.ApiError>? = null
    /** The agent's edit, applied as one server revision per change; its reply text. */
    var agentEdits: List<Pair<String, (Project) -> Project>> = emptyList()
    var agentReply = "Done."
    /** True: the turn ends as a failure after its edits, with this error. */
    var agentFailure: String? = null
    var agentStops = 0
    /** The server's change log per project: which agent turn wrote which revision. */
    val changes = mutableMapOf<String, MutableList<app.clapchat.shared.api.ChangeEntry>>()

    /** Logs [revision] of [pid] as written by the agent's turn [turnId], as the server's MCP tools do. */
    fun logAgentWrite(pid: String, revision: Long, turnId: String, tool: String? = null) {
        changes.getOrPut(pid) { mutableListOf() } += app.clapchat.shared.api.ChangeEntry(revision, app.clapchat.shared.api.ChangeActor.Agent, "agent", turnId, tool)
    }

    /** The built-in library this server offers; a test may empty it or set [libraryDown]. */
    var library = listOf(
        app.clapchat.shared.api.LibraryItem("music-upbeat-sunny", "Sunny steps", app.clapchat.shared.api.LibraryKind.Music, "Upbeat", 32_000_000, "A. Composer", "CC0 1.0", "https://example.org/sunny"),
        app.clapchat.shared.api.LibraryItem("music-chill-tide", "Low tide", app.clapchat.shared.api.LibraryKind.Music, "Chill", 40_000_000, "B. Composer", "CC0 1.0", "https://example.org/tide"),
        app.clapchat.shared.api.LibraryItem("music-epic-peak", "The peak", app.clapchat.shared.api.LibraryKind.Music, "Epic", 36_000_000, "C. Composer", "CC0 1.0", "https://example.org/peak"),
        app.clapchat.shared.api.LibraryItem("sfx-whoosh", "Whoosh", app.clapchat.shared.api.LibraryKind.Effect, "Whoosh", 600_000, "Clapchat contributors", "CC0 1.0", "generated"),
        app.clapchat.shared.api.LibraryItem("sfx-pop", "Pop", app.clapchat.shared.api.LibraryKind.Effect, "Pop", 200_000, "Clapchat contributors", "CC0 1.0", "generated"),
        app.clapchat.shared.api.LibraryItem("sfx-applause", "Applause", app.clapchat.shared.api.LibraryKind.Effect, "Crowd", 3_000_000, "D. Recordist", "CC0 1.0", "https://example.org/applause"),
    )
    var libraryDown = false
    val libraryUses = mutableListOf<String>()

    /** The real built-in stickers, read from the server's own resources so tests and screenshots show the drawings. */
    var stickers: List<app.clapchat.shared.api.StickerInfo> = ProjectJson.json.decodeFromString<app.clapchat.shared.api.StickerList>(
        java.io.File(STICKER_DIR, "stickers.json").readText()).items
    var stickersDown = false
    val stickerUses = mutableListOf<String>()

    /** The server folders with originals: what [app.clapchat.shared.api.ApiPaths.ORIGINALS] answers for each path ("" = the top); empty: off. */
    var originals = mapOf<String, app.clapchat.shared.api.OriginalsList>()
    var originalPicture: ByteArray? = null
    /** What every tool would take. */
    var estimate = app.clapchat.shared.api.ToolEstimate(5)
    /** Time left told by a tool held at work. */
    var toolEta: Long? = null

    private val exports = mutableMapOf<String, ExportJob>()
    private val toolJobs = mutableMapOf<String, ToolJob>()
    private var polls = mutableMapOf<String, Int>()

    fun addAsset(id: String, m: LocalMedia) = synchronized(this) {
        assets[id] = Asset(id, m.name, m.kind, m.size, AssetState.Ready, m.durationUs, m.width, m.height, m.hasAudio)
    }

    /** Unconfined: a request is answered on the caller's thread, so a test never waits on an IO thread. */
    val engine = MockEngine(MockEngineConfig().apply {
        dispatcher = Dispatchers.Unconfined
        addHandler { req -> synchronized(this@FakeServer) { handle(req) } }
    })

    private fun MockRequestHandleScope.handle(req: HttpRequestData) = run {
        val path = req.url.encodedPath
        val m = req.method
        when {
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/changes") -> {
                val pid = path.removePrefix(ApiPaths.PROJECTS + "/").removeSuffix("/changes")
                val since = req.url.parameters["since"]?.toLongOrNull() ?: 0
                json(app.clapchat.shared.api.ChangesReply(changes[pid].orEmpty().filter { it.revision > since }))
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/agent") && m == HttpMethod.Get -> {
                val pid = path.removePrefix(ApiPaths.PROJECTS + "/").removeSuffix("/agent")
                json(app.clapchat.shared.api.AgentChat(agentStatus, agentLines[pid].orEmpty().toList()))
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/agent/stop") -> { agentStops++; respond("", HttpStatusCode.NoContent) }
            path.startsWith(ApiPaths.PROJECTS + "/") && (path.endsWith("/agent/messages") || path.endsWith("/agent/voice")) -> {
                val pid = path.removePrefix(ApiPaths.PROJECTS + "/").substringBefore("/agent")
                agentRefusal?.let { (code, err) -> agentRefusal = null; return@run json(err, status = code) }
                val voice = path.endsWith("/agent/voice")
                val text = if (voice) {
                    val b = req.body as OutgoingContent.ByteArrayContent
                    voiceUploads += b.bytes().size to (b.contentType?.toString() ?: "")
                    heard
                } else ProjectJson.json.decodeFromString<app.clapchat.shared.api.AgentMessage>(body(req)).text
                agentMessages += text
                respond(agentTurn(pid, text, voice), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
            path == ApiPaths.LIBRARY -> if (libraryDown) respondError(HttpStatusCode.ServiceUnavailable) else json(app.clapchat.shared.api.LibraryList(library))
            path.startsWith(ApiPaths.LIBRARY + "/") && path.endsWith("/asset") && m == HttpMethod.Post -> {
                val id = path.removePrefix(ApiPaths.LIBRARY + "/").removeSuffix("/asset")
                val item = library.firstOrNull { it.id == id } ?: return@run respondError(HttpStatusCode.NotFound)
                libraryUses += id
                val a = Asset("lib-$id", "${item.title}.m4a", app.clapchat.shared.model.MediaKind.Audio, 1000, AssetState.Ready, item.durationUs, hasAudio = true)
                assets[a.id] = a
                json(a)
            }
            path == ApiPaths.ORIGINALS -> originals[req.url.parameters["path"].orEmpty()]?.let { json(it) }
                ?: json(app.clapchat.shared.api.ApiError("not_found", "There is nothing at that path. If it is on an external disk, connect it."), status = HttpStatusCode.NotFound)
            path == ApiPaths.ORIGINAL_THUMBNAIL -> originalPicture?.let { respond(it, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg")) } ?: respondError(HttpStatusCode.NotFound)
            path == ApiPaths.LINK -> {
                val wanted = ProjectJson.json.decodeFromString<app.clapchat.shared.api.LinkOriginal>(body(req)).path
                val v = originals.values.flatMap { it.videos }.first { it.path == wanted }
                val a = Asset("orig-${v.name}", v.name, app.clapchat.shared.model.MediaKind.Video, v.size, AssetState.Processing)
                assets[a.id] = a
                json(a)
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/tools/estimate") -> json(estimate)
            path == ApiPaths.STICKERS -> if (stickersDown) respondError(HttpStatusCode.ServiceUnavailable) else json(app.clapchat.shared.api.StickerList(stickers))
            path.startsWith(ApiPaths.STICKERS + "/") && path.endsWith("/image") -> {
                val id = path.removePrefix(ApiPaths.STICKERS + "/").removeSuffix("/image")
                val small = req.url.parameters["size"] == "small"
                val f = java.io.File(STICKER_DIR, if (small) "thumb/$id.png" else "$id.png")
                if (!f.exists()) respondError(HttpStatusCode.NotFound) else respond(f.readBytes(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
            }
            path.startsWith(ApiPaths.STICKERS + "/") && path.endsWith("/asset") && m == HttpMethod.Post -> {
                val id = path.removePrefix(ApiPaths.STICKERS + "/").removeSuffix("/asset")
                val item = stickers.firstOrNull { it.id == id } ?: return@run respondError(HttpStatusCode.NotFound)
                stickerUses += id
                val a = Asset("stk-$id", "${item.title}.png", app.clapchat.shared.model.MediaKind.Image, 1000, AssetState.Ready, 0, item.width, item.height)
                assets[a.id] = a
                json(a)
            }
            path.startsWith(ApiPaths.ASSETS + "/stk-") && path.endsWith("/thumbnail") -> {
                val id = path.removePrefix(ApiPaths.ASSETS + "/stk-").removeSuffix("/thumbnail")
                val f = java.io.File(STICKER_DIR, "$id.png")
                if (!f.exists()) respondError(HttpStatusCode.NotFound) else respond(f.readBytes(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
            }
            path == ApiPaths.INFO -> {
                val info = ServerInfo("fake", "test", ApiPaths.VERSION, BackendStatus("fake", true, "ready"), 720,
                    tools = tools, holdsSubject = holdsSubject, keepsStill = keepsStill, originals = originals.isNotEmpty())
                val max = maxExportShortSide
                if (max != null) json(info.copy(maxExportShortSide = max))
                else {
                    val fields = ProjectJson.json.encodeToJsonElement(ServerInfo.serializer(), info).jsonObject
                    json(JsonObject(fields - "maxExportShortSide"))
                }
            }
            path == ApiPaths.PROJECTS -> json(projects.values.map { p ->
                ProjectSummary(p.id, p.name, p.updatedAt, p.revision, app.clapchat.shared.model.TimelineOps.totalDurationUs(p),
                    app.clapchat.shared.model.TimelineOps.clips(p).size, p.format.name)
            })
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/exports") && m == HttpMethod.Post -> {
                val pid = path.removePrefix(ApiPaths.PROJECTS + "/").removeSuffix("/exports")
                val req0 = ProjectJson.json.decodeFromString<ExportRequest>(body(req))
                exportRequests += req0
                val job = ExportJob("e${exports.size + 1}", pid, projects[pid]?.revision ?: 0, ExportState.Queued, 0.0, createdAt = 0)
                exports[job.id] = job
                json(job)
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && path.endsWith("/tools") && m == HttpMethod.Post -> {
                val pid = path.removePrefix(ApiPaths.PROJECTS + "/").removeSuffix("/tools")
                val tr = ProjectJson.json.decodeFromString<ToolRequest>(body(req))
                toolRequests += tr
                val result = projects[pid]?.let { toolResult(tr, it) }
                if (holdTools) {
                    val job = ToolJob("t${toolJobs.size + 1}", pid, tr, ToolState.Running, 0.4, message = "Working", result = result, createdAt = 0, etaSeconds = toolEta)
                    toolJobs[job.id] = job
                    return@run json(job)
                }
                val job = ToolJob("t${toolJobs.size + 1}", pid, tr, if (result != null) ToolState.Done else ToolState.Failed, 1.0, result = result, createdAt = 0,
                    error = if (result == null) app.clapchat.shared.api.ApiError("tool_failed", "No result in this test") else null)
                toolJobs[job.id] = job
                json(job)
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && m == HttpMethod.Put -> {
                val p = ProjectJson.decode(body(req))
                val saved = p.copy(revision = (projects[p.id]?.revision ?: 0) + 1)
                projects[p.id] = saved
                json(saved)
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && m == HttpMethod.Delete -> when {
                deleteDown -> respondError(HttpStatusCode.ServiceUnavailable)
                projects.remove(path.removePrefix(ApiPaths.PROJECTS + "/")) == null -> respondError(HttpStatusCode.NotFound)
                else -> respond("", HttpStatusCode.NoContent)
            }
            path.startsWith(ApiPaths.PROJECTS + "/") && m == HttpMethod.Get -> {
                val p = projects[path.removePrefix(ApiPaths.PROJECTS + "/")] ?: return@run respondError(HttpStatusCode.NotFound)
                json(p)
            }
            path.startsWith(ApiPaths.ASSETS + "/") && path.endsWith("/waveform") -> {
                val a = assets[path.removePrefix(ApiPaths.ASSETS + "/").removeSuffix("/waveform")]
                if (a == null || !a.hasAudio) return@run respondError(HttpStatusCode.NotFound)
                // Words and pauses: a level that swells and falls, the same every time.
                val n = (a.durationUs * app.clapchat.shared.api.Waveform.PER_SECOND / 1_000_000).toInt()
                val levels = ByteArray(n) { i -> (40 + 180 * kotlin.math.abs(kotlin.math.sin(i / 9.0) * kotlin.math.sin(i / 31.0))).toInt().toByte() }
                respond(levels, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/octet-stream"))
            }
            path.startsWith(ApiPaths.ASSETS + "/") && path.count { it == '/' } == 4 -> {
                val a = assets[path.removePrefix(ApiPaths.ASSETS + "/")] ?: return@run respondError(HttpStatusCode.NotFound)
                json(a)
            }
            path.startsWith(ApiPaths.EXPORTS + "/") && path.endsWith("/file") ->
                respond(exportBytes, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, exportBytes.size.toString()))
            path.startsWith(ApiPaths.EXPORTS + "/") -> {
                val id = path.removePrefix(ApiPaths.EXPORTS + "/")
                val n = (polls[id] ?: 0) + 1
                polls[id] = n
                val job = exports.getValue(id).let {
                    if (n >= 2) it.copy(state = ExportState.Done, progress = 1.0, fileName = "clapchat.mp4", sizeBytes = exportBytes.size.toLong())
                    else it.copy(state = ExportState.Rendering, progress = 0.5, message = "Rendering")
                }
                exports[id] = job
                json(job)
            }
            path.startsWith(ApiPaths.TOOLS + "/") && m == HttpMethod.Delete -> {
                val id = path.removePrefix(ApiPaths.TOOLS + "/")
                cancelledTools += id
                val job = toolJobs.getValue(id).copy(state = ToolState.Failed, error = app.clapchat.shared.api.ApiError(app.clapchat.shared.api.ErrorCodes.TOOL_CANCELLED, "Stopped"))
                toolJobs[id] = job
                json(job)
            }
            path.startsWith(ApiPaths.TOOLS + "/") -> {
                val id = path.removePrefix(ApiPaths.TOOLS + "/")
                val job = toolJobs.getValue(id)
                if (job.state == ToolState.Running && !holdTools) toolJobs[id] = job.copy(state = ToolState.Done, progress = 1.0)
                json(toolJobs.getValue(id))
            }
            else -> respondError(HttpStatusCode.NotFound)
        }
    }

    /** One scripted turn as the server streams it, applying [agentEdits] to the stored project. */
    private fun agentTurn(pid: String, text: String, voice: Boolean): String {
        val turn = "turn${agentMessages.size}"
        val ev = mutableListOf<app.clapchat.shared.api.AgentEvent>()
        val lines = agentLines.getOrPut(pid) { mutableListOf() }
        val user = app.clapchat.shared.api.ChatLine("u$turn", app.clapchat.shared.api.ChatRole.User, text, 0, turn)
        lines += user
        if (voice) ev += app.clapchat.shared.api.AgentEvent("heard", turn, text = text)
        ev += app.clapchat.shared.api.AgentEvent("turn", turn, line = user)
        ev += app.clapchat.shared.api.AgentEvent("tool", turn, tool = "read_timeline")
        for ((tool, change) in agentEdits) {
            ev += app.clapchat.shared.api.AgentEvent("tool", turn, tool = tool)
            val p = projects.getValue(pid)
            val next = change(p).copy(revision = p.revision + 1)
            projects[pid] = next
            logAgentWrite(pid, next.revision, turn, tool)
            ev += app.clapchat.shared.api.AgentEvent("edit", turn, revision = next.revision, tool = tool)
        }
        agentReply.chunked(6).forEach { ev += app.clapchat.shared.api.AgentEvent("text", turn, text = it) }
        val failed = agentFailure
        val line = app.clapchat.shared.api.ChatLine("a$turn", app.clapchat.shared.api.ChatRole.Agent, agentReply, 0, turn,
            if (failed == null) app.clapchat.shared.api.TurnState.Done else app.clapchat.shared.api.TurnState.Failed, agentEdits.size, failed)
        lines += line
        ev += app.clapchat.shared.api.AgentEvent(if (failed == null) "done" else "error", turn, line = line)
        return ev.joinToString("") { "event: ${it.type}\ndata: ${ProjectJson.json.encodeToString(app.clapchat.shared.api.AgentEvent.serializer(), it)}\n\n" }
    }

    private fun body(req: HttpRequestData): String = when (val b = req.body) {
        is OutgoingContent.ByteArrayContent -> b.bytes().decodeToString()
        else -> error("unexpected body ${b::class}")
    }

    private inline fun <reified T> MockRequestHandleScope.json(value: T, s: KSerializer<T> = serializer(), status: HttpStatusCode = HttpStatusCode.OK) =
        respond(ProjectJson.json.encodeToString(s, value), status, headersOf(HttpHeaders.ContentType, "application/json"))
}

/** The server module's sticker resources, seen from the app module where its tests run. */
private val STICKER_DIR = java.io.File("../server/src/main/resources/stickers")
