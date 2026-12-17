package app.clapchat.server.agent

import app.clapchat.server.ApiFailure
import app.clapchat.server.Store
import app.clapchat.server.badRequest
import app.clapchat.shared.api.AgentMessage
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ApiPaths
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.ProjectJson
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.cacheControl
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream

/** How often an open event stream gets a comment line, so proxies do not close a quiet turn. */
const val KEEP_ALIVE_MS = 15_000L

/** The chat routes under a project, plus its change log. Mounted inside the token-protected block. */
fun Route.agentRoutes(agent: AgentService, changes: ChangeLog) {
    get("${ApiPaths.PROJECTS}/{id}/agent") { call.respond(agent.chat(call.projectId())) }
    post("${ApiPaths.PROJECTS}/{id}/agent/messages") {
        val id = call.projectId()
        call.stream(agent, agent.start(id, call.receive<AgentMessage>().text))
    }
    post("${ApiPaths.PROJECTS}/{id}/agent/voice") {
        val id = call.projectId()
        val audio = call.receiveLimited(Limits.AGENT_VOICE_BYTES)
        call.stream(agent, agent.startVoice(id, audio, extensionOf(call.request.contentType())))
    }
    post("${ApiPaths.PROJECTS}/{id}/agent/stop") {
        agent.stop(call.projectId())
        call.respond(HttpStatusCode.NoContent)
    }
    get("${ApiPaths.PROJECTS}/{id}/changes") {
        val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
        call.respond(changes.since(call.projectId(), since))
    }
}

private fun ApplicationCall.projectId(): String = parameters["id"]?.let { Store.safe(it) } ?: throw badRequest("Invalid id")

/** Server-sent events: `event: <type>` and one JSON `data:` line per [app.clapchat.shared.api.AgentEvent]. */
private suspend fun ApplicationCall.stream(agent: AgentService, turn: AgentService.Running) {
    response.cacheControl(CacheControl.NoCache(null))
    // Reverse proxies (nginx, Traefik with buffering) must pass each event at once.
    response.header("X-Accel-Buffering", "no")
    response.header(ApiPaths.TURN, turn.turnId)
    respondBytesWriter(ContentType.Text.EventStream) {
        val lock = Mutex()
        coroutineScope {
            val beat = launch {
                while (true) { delay(KEEP_ALIVE_MS); lock.withLock { writeStringUtf8(": keep-alive\n\n"); flush() } }
            }
            agent.events(turn).collect { e ->
                lock.withLock {
                    writeStringUtf8("event: ${e.type}\ndata: ${ProjectJson.json.encodeToString(app.clapchat.shared.api.AgentEvent.serializer(), e)}\n\n")
                    flush()
                }
            }
            beat.cancel()
        }
    }
}

private suspend fun ApplicationCall.receiveLimited(max: Long): ByteArray {
    val ch = receiveChannel()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = ch.readAvailable(buf, 0, buf.size)
        if (n == -1) break
        out.write(buf, 0, n)
        if (out.size() > max) throw ApiFailure(413, ApiError(ErrorCodes.BAD_REQUEST, "That recording is too long. Keep voice messages under a minute."))
    }
    return out.toByteArray()
}

private fun extensionOf(type: ContentType): String = when (type.withoutParameters().toString().lowercase()) {
    "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
    "audio/ogg", "audio/opus" -> "ogg"
    "audio/webm" -> "webm"
    "audio/3gpp" -> "3gp"
    "audio/aac" -> "aac"
    "audio/mpeg" -> "mp3"
    else -> "m4a"
}
