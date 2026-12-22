package app.clapchat.server.backend

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong

class McpToolError(val tool: String, message: String) : Exception(message)

/**
 * A minimal MCP client over Streamable HTTP: initialize, list tools, call tools. Replies may come as
 * plain JSON or as a short SSE stream; both are handled. One instance is one MCP session.
 */
class McpClient(
    private val http: HttpClient,
    private val endpoint: String,
    private val token: String?,
    private val hostHeader: String? = null,
    private val clientName: String = "clapchat-server",
    /** Longest wait for one answer; null keeps [http]'s own. Taking in a hundred large clips is one call. */
    private val answerMs: Long? = null,
) {
    private val ids = AtomicLong(1)
    private var sessionId: String? = null
    var serverInfo: JsonObject? = null; private set
    var instructions: String? = null; private set

    suspend fun initialize() {
        val result = request("initialize", buildJsonObject {
            put("protocolVersion", "2025-03-26")
            put("capabilities", JsonObject(emptyMap()))
            put("clientInfo", buildJsonObject { put("name", clientName); put("version", "1") })
        })
        serverInfo = result["serverInfo"]?.jsonObject
        instructions = result["instructions"]?.jsonPrimitive?.contentOrNull
        notify("notifications/initialized")
    }

    suspend fun toolNames(): Set<String> =
        request("tools/list", JsonObject(emptyMap()))["tools"]?.jsonArray?.map { it.jsonObject["name"]!!.jsonPrimitive.content }?.toSet() ?: emptySet()

    /**
     * Calls [name] and returns its result parsed as JSON (text content that is JSON) or wrapped as
     * {"text": ...}. A tool-level error, or a result whose `outcome` is "failed", throws [McpToolError].
     */
    suspend fun call(name: String, args: JsonObject): JsonObject {
        val result = request("tools/call", buildJsonObject { put("name", name); put("arguments", args) })
        val text = result["content"]?.jsonArray?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }?.joinToString("\n") ?: ""
        val parsed = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: buildJsonObject { put("text", text) }
        val isError = result["isError"]?.jsonPrimitive?.let { runCatching { it.boolean }.getOrNull() } == true
        val failed = parsed["outcome"]?.jsonPrimitive?.contentOrNull == "failed" || parsed["ok"]?.jsonPrimitive?.contentOrNull == "false"
        if (isError || failed) {
            val msg = parsed["message"]?.jsonPrimitive?.contentOrNull ?: parsed["error"]?.toString() ?: text
            throw McpToolError(name, msg.take(800))
        }
        return parsed
    }

    private suspend fun notify(method: String) {
        post(buildJsonObject { put("jsonrpc", "2.0"); put("method", method) })
    }

    private suspend fun request(method: String, params: JsonObject): JsonObject {
        val id = ids.getAndIncrement()
        val reply = post(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
            ?: throw McpToolError(method, "Empty reply")
        reply["error"]?.let { throw McpToolError(method, it.jsonObject["message"]?.jsonPrimitive?.contentOrNull ?: it.toString()) }
        return reply["result"]?.jsonObject ?: JsonObject(emptyMap())
    }

    private suspend fun post(body: JsonObject): JsonObject? {
        val resp = http.post(endpoint) {
            answerMs?.let { timeout { requestTimeoutMillis = it } }
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            hostHeader?.let { header(HttpHeaders.Host, it); header(HttpHeaders.Origin, "http://$it") }
            sessionId?.let { header("mcp-session-id", it) }
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        resp.headers["mcp-session-id"]?.let { sessionId = it }
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) throw McpToolError(body["method"]?.jsonPrimitive?.contentOrNull ?: "?", "HTTP ${resp.status.value}: ${text.take(300)}")
        if (text.isBlank()) return null
        val payload = if (text.trimStart().startsWith("{")) text else
            text.lineSequence().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }.lastOrNull { it.startsWith("{") } ?: return null
        return Json.parseToJsonElement(payload).jsonObject
    }
}

fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.contentOrNull
