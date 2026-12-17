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
import kotlinx.serialization.serializer

/**
 * The companion server's API in memory, enough for the app: projects with revisions, assets that are
 * ready at once, exports that finish on the second poll, and tools whose result the test supplies.
 */
class FakeServer(val tools: List<ToolKind> = emptyList()) {
    companion object { const val URL = "http://clapchat.test:8790" }

    val projects = mutableMapOf<String, Project>()
    val assets = mutableMapOf<String, Asset>()
    val exportRequests = mutableListOf<ExportRequest>()
    val toolRequests = mutableListOf<ToolRequest>()
    /** What a tool returns for a request; unset tools fail. */
    var toolResult: (ToolRequest, Project) -> ToolResult? = { _, _ -> null }
    /** The bytes every export "renders". */
    val exportBytes = ByteArray(64 * 1024) { (it % 251).toByte() }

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
            path == ApiPaths.INFO -> json(ServerInfo("fake", "test", ApiPaths.VERSION, BackendStatus("fake", true, "ready"), 720, tools = tools))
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
            path.startsWith(ApiPaths.PROJECTS + "/") && m == HttpMethod.Get -> {
                val p = projects[path.removePrefix(ApiPaths.PROJECTS + "/")] ?: return@run respondError(HttpStatusCode.NotFound)
                json(p)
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
            path.startsWith(ApiPaths.TOOLS + "/") -> json(toolJobs.getValue(path.removePrefix(ApiPaths.TOOLS + "/")))
            else -> respondError(HttpStatusCode.NotFound)
        }
    }

    private fun body(req: HttpRequestData): String = when (val b = req.body) {
        is OutgoingContent.ByteArrayContent -> b.bytes().decodeToString()
        else -> error("unexpected body ${b::class}")
    }

    private inline fun <reified T> MockRequestHandleScope.json(value: T, s: KSerializer<T> = serializer()) =
        respond(ProjectJson.json.encodeToString(s, value), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
}
