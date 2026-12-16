package app.clapchat.shared.api

import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable

/** An API call that failed, with the server's [ApiError] when it sent one. */
class ApiException(val status: Int, val error: ApiError) : Exception("${error.code}: ${error.message}")

/**
 * Client for the companion server's API v1. The platform [HttpClient] engine is chosen by the caller,
 * so the same class runs in the app, in the server's tests and in end-to-end checks.
 */
class ClapchatClient(
    val baseUrl: String,
    private val token: String,
    engineClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
) {
    private val http: HttpClient = engineClient {
        install(ContentNegotiation) { json(ProjectJson.json) }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 120_000
        }
        defaultRequest { url(baseUrl.trimEnd('/') + "/") }
        expectSuccess = false
    }

    fun close() = http.close()

    /** Absolute URL of a server path, for players and image loaders that fetch on their own. */
    fun url(path: String): String = baseUrl.trimEnd('/') + path

    val authorizationHeader: Pair<String, String> get() = "Authorization" to "Bearer $token"

    suspend fun info(): ServerInfo = http.get(ApiPaths.INFO.drop(1)) { bearerAuth(token) }.ok()

    suspend fun projects(): List<ProjectSummary> = http.get(ApiPaths.PROJECTS.drop(1)) { bearerAuth(token) }.ok()

    suspend fun project(id: String): Project = http.get(ApiPaths.project(id).drop(1)) { bearerAuth(token) }.ok()

    /** Saves [project]; fails with [ErrorCodes.CONFLICT] when the server has a newer revision. */
    suspend fun save(project: Project): Project = http.put(ApiPaths.project(project.id).drop(1)) {
        bearerAuth(token)
        header(ApiPaths.BASE_REVISION, project.revision.toString())
        contentType(ContentType.Application.Json)
        setBody(project)
    }.ok()

    suspend fun deleteProject(id: String) {
        http.delete(ApiPaths.project(id).drop(1)) { bearerAuth(token) }.ok<Unit>()
    }

    suspend fun createUpload(req: CreateUpload): UploadStatus = http.post(ApiPaths.UPLOADS.drop(1)) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(req)
    }.ok()

    suspend fun uploadStatus(id: String): UploadStatus = http.get(ApiPaths.upload(id).drop(1)) { bearerAuth(token) }.ok()

    /** Sends one chunk at [offset]; the reply carries the offset the server now holds. */
    suspend fun uploadChunk(id: String, offset: Long, bytes: ByteArray): UploadStatus = http.patch(ApiPaths.upload(id).drop(1)) {
        bearerAuth(token)
        header(ApiPaths.UPLOAD_OFFSET, offset.toString())
        contentType(ContentType.Application.OctetStream)
        setBody(bytes)
    }.ok()

    suspend fun asset(id: String): Asset = http.get(ApiPaths.asset(id).drop(1)) { bearerAuth(token) }.ok()

    /** Raw bytes of a server path (thumbnails, filmstrips), or null when it is not there yet. */
    suspend fun bytes(path: String): ByteArray? {
        val resp = http.get(path.removePrefix("/")) { bearerAuth(token) }
        return if (resp.status.isSuccess()) resp.readRawBytes() else null
    }

    suspend fun startExport(projectId: String, req: ExportRequest = ExportRequest()): ExportJob =
        http.post(ApiPaths.projectExports(projectId).drop(1)) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(req)
        }.ok()

    suspend fun startTool(projectId: String, req: ToolRequest): ToolJob = http.post(ApiPaths.projectTools(projectId).drop(1)) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(req)
    }.ok()

    suspend fun tool(id: String): ToolJob = http.get(ApiPaths.tool(id).drop(1)) { bearerAuth(token) }.ok()

    /** True when [ApiPaths] `/health` answers within the client's timeouts. */
    suspend fun health(): Boolean = runCatching { http.get("health").status.isSuccess() }.getOrDefault(false)

    suspend fun export(id: String): ExportJob = http.get(ApiPaths.export(id).drop(1)) { bearerAuth(token) }.ok()

    /** Stops a queued or running export on the server; returns the job as it ended. */
    suspend fun cancelExport(id: String): ExportJob = http.delete(ApiPaths.export(id).drop(1)) { bearerAuth(token) }.ok()

    /** Streams the finished file to [sink], reporting (bytes so far, total or -1). */
    suspend fun downloadExport(id: String, sink: suspend (ByteArray, Int) -> Unit, progress: (Long, Long) -> Unit = { _, _ -> }) {
        http.prepareGet(ApiPaths.exportFile(id).drop(1)) { bearerAuth(token) }.execute { resp ->
            if (!resp.status.isSuccess()) resp.ok<Unit>()
            val total = resp.contentLength() ?: -1L
            val channel: ByteReadChannel = resp.bodyAsChannel()
            val buf = ByteArray(256 * 1024)
            var done = 0L
            while (true) {
                val n = channel.readAvailable(buf, 0, buf.size)
                if (n == -1) break
                if (n == 0) continue
                sink(buf, n)
                done += n
                progress(done, total)
            }
        }
    }

    private suspend inline fun <reified T> HttpResponse.ok(): T {
        if (status.isSuccess()) return if (T::class == Unit::class) Unit as T else body()
        val text = runCatching { bodyAsText() }.getOrDefault("")
        val err = runCatching { ProjectJson.json.decodeFromString(ApiError.serializer(), text) }.getOrElse {
            ApiError(if (status.value == 401) ErrorCodes.UNAUTHORIZED else ErrorCodes.INTERNAL, text.ifBlank { status.description })
        }
        throw ApiException(status.value, err)
    }
}
