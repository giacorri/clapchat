package app.clapchat.server

import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.NoBackend
import app.clapchat.server.backend.OpenChatCutBackend
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ProjectSummary
import app.clapchat.shared.api.ServerInfo
import app.clapchat.shared.api.ToolRequest
import app.clapchat.server.tools.ToolService
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.TimelineOps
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
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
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
class Services(val config: Config, val token: String, backend: EditingBackend? = null) {
    val store = Store(config)
    val media = Media(config)
    val assets = AssetService(config, store, media)
    val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 10_000 }
        expectSuccess = false
    }
    val backend: EditingBackend = backend ?: when (config.backend) {
        "openchatcut" -> OpenChatCutBackend(config.openChatCut, http, store.backendDir)
        else -> NoBackend()
    }
    val exports = ExportService(store, this.backend)
    val tools = ToolService(config, store, assets)
    val mcp = TimelineMcp(store)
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
            call.respond(HttpStatusCode.Conflict, ApiError(ErrorCodes.CONFLICT, "The project changed on the server (revision ${e.current.revision}). Reload it."))
        }
        exception<SerializationException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(ErrorCodes.BAD_REQUEST, "Invalid JSON: ${e.message}")) }
        exception<IllegalArgumentException> { call, e -> call.respond(HttpStatusCode.BadRequest, ApiError(ErrorCodes.BAD_REQUEST, e.message ?: "Bad request")) }
        exception<Throwable> { call, e ->
            if (e is ClosedByteChannelException || e is ChannelWriteException && e.cause is ClosedByteChannelException) {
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
                    addresses = ServerAddresses.all(s.config), tools = s.tools.available()))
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
                call.respond(s.store.saveProject(TimelineOps.normalize(incoming), base))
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
            get("${ApiPaths.ASSETS}/{id}") { call.respond(s.store.asset(call.id())?.asset ?: throw notFound("Asset")) }
            get("${ApiPaths.ASSETS}/{id}/proxy") {
                val dir = s.store.assetCache(call.id())
                val file = listOf("proxy.mp4", "proxy.jpg", "proxy.m4a").map { dir.resolve(it) }.firstOrNull { it.exists() } ?: throw notFound("Proxy")
                call.respond(LocalPathContent(file))
            }
            get("${ApiPaths.ASSETS}/{id}/thumbnail") {
                val file = s.store.assetCache(call.id()).resolve("thumbnail.jpg").takeIf { it.exists() } ?: throw notFound("Thumbnail")
                call.respond(LocalPathContent(file, ContentType.Image.JPEG))
            }
            get("${ApiPaths.ASSETS}/{id}/filmstrip") {
                val file = s.store.assetCache(call.id()).resolve("filmstrip.jpg").takeIf { it.exists() } ?: throw notFound("Filmstrip")
                call.respond(LocalPathContent(file, ContentType.Image.JPEG))
            }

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
            get("${ApiPaths.TOOLS}/{id}") { call.respond(s.store.tool(call.id()) ?: throw notFound("Tool job")) }

            // --- the timeline over MCP (Streamable HTTP, JSON replies, stateless)
            post(ApiPaths.MCP) {
                val body = Json.parseToJsonElement(call.receiveText())
                val replies = when (body) {
                    is JsonArray -> body.mapNotNull { s.mcp.handle(it.jsonObject) }.let { if (it.isEmpty()) null else JsonArray(it) }
                    is JsonObject -> s.mcp.handle(body)
                    else -> throw badRequest("Expected a JSON-RPC message")
                }
                if (replies == null) call.respond(HttpStatusCode.Accepted) else call.respondText(replies.toString(), ContentType.Application.Json)
            }
            get(ApiPaths.MCP) { call.respond(HttpStatusCode.MethodNotAllowed) }
        }
    }
}

private fun ApplicationCall.id(): String = parameters["id"]?.let { Store.safe(it) } ?: throw badRequest("Invalid id")

private fun Project.summary() = ProjectSummary(
    id = id, name = name, updatedAt = updatedAt, revision = revision,
    durationUs = TimelineOps.totalDurationUs(this), clipCount = TimelineOps.clips(this).size,
    format = format.label, coverAssetId = TimelineOps.clips(this).firstOrNull()?.assetId,
)

private fun constantTimeEquals(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
