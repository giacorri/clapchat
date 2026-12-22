package app.clapchat.server

import app.clapchat.server.agent.AgentService
import app.clapchat.server.agent.ApiBrain
import app.clapchat.server.agent.Brain
import app.clapchat.server.agent.ChangeLog
import app.clapchat.server.agent.ClaudeCli
import app.clapchat.server.agent.CliBrain
import app.clapchat.server.agent.CodexCli
import app.clapchat.server.agent.McpTarget
import app.clapchat.server.agent.Voice
import app.clapchat.server.agent.agentRoutes
import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.FfmpegBackend
import app.clapchat.server.backend.LinkedWindows
import app.clapchat.server.backend.NoBackend
import app.clapchat.server.backend.OpenChatCutBackend
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.LibraryList
import app.clapchat.shared.api.MergeReport
import app.clapchat.shared.api.StickerList
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.LinkOriginal
import app.clapchat.shared.api.ProjectSummary
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.api.ToolRequest
import app.clapchat.server.tools.ToolService
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.newId
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.http.content.LocalPathContent
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.request.receiveStream
import io.ktor.server.request.receiveText
import app.clapchat.server.tools.Proc
import app.clapchat.server.tools.VideoTools
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.slf4j.event.Level
import java.security.MessageDigest
import kotlin.io.path.exists

object Version {
    val current: String by lazy { Version::class.java.`package`?.implementationVersion ?: "dev" }
}

/** Everything the routes need, built once from [Config]. */
class Services(val config: Config, val token: String, backend: EditingBackend? = null, brains: List<Brain>? = null, voice: Voice? = null) {
    val store = Store(config)
    val media = Media(config)
    val assets = AssetService(config, store, media)
    val originals = Originals(config, media, store.cacheDir.resolve("originals"))
    val library = Library(store, assets)
    val stickers = Stickers(store, assets)
    val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 10_000 }
        expectSuccess = false
    }
    private val video = VideoTools(config.tools, Proc(config.tools), config.ffmpeg, config.ffprobe)
    val backend: EditingBackend = backend ?: when (config.backend) {
        "openchatcut" -> FfmpegBackend(LinkedWindows(OpenChatCutBackend(config.openChatCut, http, store.backendDir), store, media, video, config.diskReserveBytes),
            config.ffmpeg, config.ffprobe, config.fastExport, config.tools.stallSeconds * 1000)
        else -> NoBackend()
    }
    val exports = ExportService(store, this.backend, media, SpeedCurves(store, media, video))
    val tools = ToolService(config, store, assets)
    val changes = ChangeLog(store, config.dataDir)
    val mcp = TimelineMcp(store, changes, stickers, tools)
    val agent = AgentService(store, changes, config.agent, config.dataDir, brains ?: defaultBrains(), voice ?: Voice(config, tools))

    private fun defaultBrains(): List<Brain> {
        val target = McpTarget(config.agent.mcpUrl(config.host, config.port), token)
        val work = config.dataDir.resolve("agent").resolve("work")
        return listOf(
            CliBrain(CodexCli, config.agent, target, work, config.agent.codexPath),
            CliBrain(ClaudeCli, config.agent, target, work, config.agent.claudePath),
            ApiBrain(config.agent, mcp, http),
        )
    }
}

fun Application.clapchat(s: Services) {
    install(ContentNegotiation) { json(ProjectJson.json) }
    install(PartialContent)
    install(AutoHeadResponse)
    install(CallLogging) {
        level = Level.INFO
        // Chunk uploads and progress polls would drown everything else.
        filter { it.request.httpMethod.value != "PATCH" && !it.request.path().startsWith(ApiPaths.EXPORTS) && !it.request.path().startsWith(ApiPaths.TOOLS) }
    }
    install(Authentication) {
        bearer("token") {
            authenticate { cred -> if (constantTimeEquals(cred.token, s.token)) UserIdPrincipal("app") else null }
        }
    }
    install(StatusPages) {
        exception<ApiFailure> { call, e -> call.respond(HttpStatusCode.fromValue(e.status), e.error) }
        exception<RevisionConflict> { call, e ->
            call.respond(HttpStatusCode.Conflict, ApiError(ErrorCodes.CONFLICT, e.message!!))
        }
        exception<SerializationException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(ErrorCodes.BAD_REQUEST, "Invalid JSON: ${e.message}")) }
        exception<IllegalArgumentException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(ErrorCodes.BAD_REQUEST, e.message ?: "Bad request")) }
        exception<Throwable> { call, e ->
            if (clientWentAway(e)) {
                call.application.environment.log.debug("Client closed the connection for {}", call.request.path())
            } else {
                call.application.environment.log.error("Unhandled", e)
                call.respond(HttpStatusCode.InternalServerError, ApiError(ErrorCodes.INTERNAL, "Server error: ${e.message}"))
            }
        }
        status(HttpStatusCode.Unauthorized) { call, _ ->
            call.respond(HttpStatusCode.Unauthorized, ApiError(ErrorCodes.UNAUTHORIZED, "Wrong or missing token. Pair the app again."))
        }
    }

    routing {
        get("/") { call.respondText("Clapchat companion server ${Version.current}. API at ${ApiPaths.BASE}, MCP at ${ApiPaths.MCP}.") }
        get("/health") { call.respondText("ok") }

        authenticate("token") {
            get(ApiPaths.INFO) {
                call.respond(ServerInfo("Clapchat", Version.current, ApiPaths.VERSION, s.backend.status(), s.config.proxyShortSide,
                    addresses = ServerAddresses.all(s.config), tools = s.tools.available(), holdsSubject = s.tools.holdsSubject(), keepsStill = s.tools.keepsStill(),
                    maxExportShortSide = s.backend.maxExportShortSide, originals = s.config.linkRoots.isNotEmpty()))
            }

            // --- projects
            get(ApiPaths.PROJECTS) {
                call.respond(s.store.projects().sortedByDescending { it.updatedAt }.map { it.summary() })
            }
            get("${ApiPaths.PROJECTS}/{id}") {
                call.respond(s.store.project(call.id()) ?: throw notFound("Project"))
            }
            put("${ApiPaths.PROJECTS}/{id}") {
                val incoming = ProjectJson.decode(call.receiveText())
                if (incoming.id != call.id()) throw badRequest("Project id does not match the URL")
                val base = call.request.header(ApiPaths.BASE_REVISION)?.toLongOrNull() ?: incoming.revision
                val next = TimelineOps.normalize(incoming)
                val saved = if (call.request.header(ApiPaths.ON_CONFLICT) == ApiPaths.REJECT) MergedSave(s.store.saveProject(next, base))
                    else s.store.mergeProject(next, base)
                if (saved.written) s.changes.recordApp(saved.project.id, saved.project.revision)
                call.respond(saved.body())
            }
            delete("${ApiPaths.PROJECTS}/{id}") {
                if (!s.store.deleteProject(call.id())) throw notFound("Project")
                call.respond(HttpStatusCode.NoContent)
            }

            // --- uploads and assets
            post(ApiPaths.UPLOADS) { call.respond(HttpStatusCode.Created, s.assets.create(call.receive<CreateUpload>())) }
            get("${ApiPaths.UPLOADS}/{id}") { call.respond(s.assets.status(call.id())) }
            patch("${ApiPaths.UPLOADS}/{id}") {
                val offset = call.request.header(ApiPaths.UPLOAD_OFFSET)?.toLongOrNull() ?: throw badRequest("Missing ${ApiPaths.UPLOAD_OFFSET}")
                val status = s.assets.append(call.id(), offset, call.receiveStream())
                call.response.header(ApiPaths.UPLOAD_OFFSET, status.offset.toString())
                call.respond(status)
            }
            post(ApiPaths.LINK) { call.respond(HttpStatusCode.Created, s.assets.link(call.receive<LinkOriginal>())) }
            get(ApiPaths.ORIGINALS) { call.respond(s.originals.list(call.request.queryParameters["path"])) }
            get(ApiPaths.ORIGINAL_THUMBNAIL) {
                call.respond(LocalPathContent(s.originals.thumbnail(call.request.queryParameters["path"] ?: throw badRequest("Which video? Give its path."))))
            }
            get("${ApiPaths.ASSETS}/{id}") { call.respond(s.store.asset(call.id())?.served() ?: throw notFound("Asset")) }
            get("${ApiPaths.ASSETS}/{id}/proxy") {
                val dir = s.store.assetCache(call.id())
                val file = listOf("proxy.mp4", "proxy.jpg", Media.ALPHA_PROXY, "proxy.m4a").map { dir.resolve(it) }.firstOrNull { it.exists() } ?: throw notFound("Proxy")
                call.respond(LocalPathContent(file))
            }
            get("${ApiPaths.ASSETS}/{id}/${ApiPaths.LAYER}") {
                val file = s.store.assetCache(call.id()).resolve(Media.LAYER_PROXY).takeIf { it.exists() } ?: throw notFound("Layer")
                call.respond(LocalPathContent(file))
            }
            get("${ApiPaths.ASSETS}/{id}/thumbnail") {
                val dir = s.store.assetCache(call.id())
                dir.resolve(Media.ALPHA_THUMBNAIL).takeIf { it.exists() }?.let { return@get call.respond(LocalPathContent(it, ContentType.Image.PNG)) }
                val file = dir.resolve("thumbnail.jpg").takeIf { it.exists() }
                    // A linked original may wait behind long ones: its picture needs none of that.
                    ?: s.store.asset(call.id())?.takeIf { it.asset.kind == MediaKind.Video && s.store.isLinked(it) }
                        ?.let { r -> runCatching { s.store.original(r).toRealPath() }.getOrNull() }?.let { s.originals.thumbnail(it.toString()) }
                    ?: throw notFound("Thumbnail")
                call.respond(LocalPathContent(file, ContentType.Image.JPEG))
            }
            get("${ApiPaths.ASSETS}/{id}/filmstrip") {
                val file = s.store.assetCache(call.id()).resolve("filmstrip.jpg").takeIf { it.exists() } ?: throw notFound("Filmstrip")
                call.respond(LocalPathContent(file, ContentType.Image.JPEG))
            }
            get("${ApiPaths.ASSETS}/{id}/waveform") {
                val file = s.assets.waveform(call.id()) ?: throw notFound("Waveform")
                call.respond(LocalPathContent(file, ContentType.Application.OctetStream))
            }

            // --- the built-in library of music and sound effects
            get(ApiPaths.LIBRARY) { call.respond(LibraryList(s.library.items())) }
            get("${ApiPaths.LIBRARY}/{id}/audio") {
                val bytes = s.library.bytes(call.id()) ?: throw notFound("Library item")
                call.respondBytes(bytes, ContentType.parse("audio/mp4"))
            }
            post("${ApiPaths.LIBRARY}/{id}/asset") { call.respond(s.library.asset(call.id()) ?: throw notFound("Library item")) }

            // --- the built-in stickers
            get(ApiPaths.STICKERS) { call.respond(StickerList(s.stickers.items())) }
            get("${ApiPaths.STICKERS}/{id}/image") {
                val bytes = s.stickers.bytes(call.id(), small = call.request.queryParameters["size"] == "small") ?: throw notFound("Sticker")
                call.response.header(HttpHeaders.CacheControl, "max-age=86400")
                call.respondBytes(bytes, ContentType.Image.PNG)
            }
            post("${ApiPaths.STICKERS}/{id}/asset") { call.respond(s.stickers.asset(call.id()) ?: throw notFound("Sticker")) }

            // --- exports
            post("${ApiPaths.PROJECTS}/{id}/exports") {
                val project = s.store.project(call.id()) ?: throw notFound("Project")
                val req = runCatching { call.receive<ExportRequest>() }.getOrDefault(ExportRequest())
                call.respond(HttpStatusCode.Accepted, s.exports.start(project, req))
            }
            get("${ApiPaths.EXPORTS}/{id}") { call.respond(s.store.export(call.id()) ?: throw notFound("Export")) }
            delete("${ApiPaths.EXPORTS}/{id}") { call.respond(s.exports.cancel(call.id())) }
            get("${ApiPaths.EXPORTS}/{id}/file") {
                val job = s.store.export(call.id()) ?: throw notFound("Export")
                if (job.state != ExportState.Done) throw ApiFailure(409, ApiError(ErrorCodes.BAD_REQUEST, "The export is not finished yet"))
                val file = s.store.exportFile(job.id).takeIf { it.exists() } ?: throw notFound("Export file")
                call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, job.fileName ?: "clapchat.mp4").toString())
                call.respond(LocalPathContent(file, ContentType.Video.MP4))
            }

            // --- server tools: the app applies the result itself
            post("${ApiPaths.PROJECTS}/{id}/tools") {
                val project = s.store.project(call.id()) ?: throw notFound("Project")
                call.respond(HttpStatusCode.Accepted, s.tools.start(project, call.receive<ToolRequest>()))
            }
            post("${ApiPaths.PROJECTS}/{id}/tools/estimate") {
                val project = s.store.project(call.id()) ?: throw notFound("Project")
                call.respond(s.tools.estimate(project, call.receive<ToolRequest>()))
            }
            get("${ApiPaths.TOOLS}/{id}") { call.respond(s.store.tool(call.id()) ?: throw notFound("Tool job")) }
            delete("${ApiPaths.TOOLS}/{id}") { call.respond(s.tools.cancel(call.id()) ?: throw notFound("Tool job")) }

            // --- the in-app agent: chat turns and the change log
            agentRoutes(s.agent, s.changes)

            // --- the timeline over MCP (Streamable HTTP, JSON replies); a session id only groups writes into turns
            post(ApiPaths.MCP) {
                val body = Json.parseToJsonElement(call.receiveText())
                val initializing = (body as? JsonObject ?: (body as? JsonArray)?.firstOrNull() as? JsonObject)?.get("method")?.toString() == "\"initialize\""
                val session = call.request.header(ApiPaths.MCP_SESSION) ?: if (initializing) newId().also { call.response.header(ApiPaths.MCP_SESSION, it) } else null
                val caller = TimelineMcp.Caller(turnId = call.request.header(ApiPaths.TURN)?.takeIf { it.isNotBlank() }, sessionKey = session ?: "token")
                val replies = when (body) {
                    is JsonArray -> body.mapNotNull { s.mcp.handle(it.jsonObject, caller) }.let { if (it.isEmpty()) null else JsonArray(it) }
                    is JsonObject -> s.mcp.handle(body, caller)
                    else -> throw badRequest("Expected a JSON-RPC message")
                }
                if (replies == null) call.respond(HttpStatusCode.Accepted) else call.respondText(replies.toString(), ContentType.Application.Json)
            }
            get(ApiPaths.MCP) { call.respond(HttpStatusCode.MethodNotAllowed) }
        }
    }
}

private fun ApplicationCall.id(): String = parameters["id"]?.let { Store.safe(it) } ?: throw badRequest("Invalid id")

/** The saved project, with what was merged beside its own fields. */
private fun MergedSave.body(): JsonObject {
    val json = ProjectJson.json
    val fields = json.encodeToJsonElement(Project.serializer(), project).jsonObject
    return if (merge == null) fields else JsonObject(fields + ("merge" to json.encodeToJsonElement(MergeReport.serializer(), merge)))
}

private fun Project.summary() = ProjectSummary(
    id = id, name = name, updatedAt = updatedAt, revision = revision,
    durationUs = TimelineOps.totalDurationUs(this), clipCount = TimelineOps.clips(this).size,
    format = format.label, coverAssetId = TimelineOps.clips(this).firstOrNull()?.assetId,
)

/**
 * The client closed the connection mid-response (a player dropping a stream on seek). Depending on timing
 * Netty reports it as a closed channel or as the response's job being cancelled; either way there is no one
 * to answer. A timeout is a [CancellationException] too, but a real failure.
 */
internal fun clientWentAway(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any {
    it is ClosedByteChannelException || it is ChannelWriteException && it.cause is ClosedByteChannelException ||
        it is CancellationException && it !is TimeoutCancellationException
}

private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
