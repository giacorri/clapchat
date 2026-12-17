package app.clapchat.server.agent

import app.clapchat.server.TimelineMcp
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Claude through the Anthropic Messages API with the owner's ANTHROPIC_API_KEY: a plain tool loop over
 * Clapchat's MCP tools, called in-process with the turn's id, so its writes are tagged like a CLI's.
 */
class ApiBrain(
    private val config: AgentConfig,
    private val mcp: TimelineMcp,
    private val http: HttpClient,
) : Brain {
    override val kind = "api"
    override val label = "Claude (API key)"

    companion object {
        const val DEFAULT_MODEL = "claude-sonnet-5-5"
        const val API_VERSION = "2023-06-01"
        const val MAX_TOKENS = 2048
    }

    override suspend fun check(): String? = if (config.anthropicKey == null) "ANTHROPIC_API_KEY is not set on the server" else null

    /** Clapchat's tools in the Messages API shape. */
    suspend fun tools(): JsonArray {
        val listed = mcp.handle(rpc("tools/list", JsonObject(emptyMap())))!!["result"]!!.jsonObject["tools"]!!.jsonArray
        return buildJsonArray {
            listed.forEach { t ->
                val o = t.jsonObject
                addJsonObject { put("name", o["name"]!!); put("description", o["description"]!!); put("input_schema", o["inputSchema"]!!) }
            }
        }
    }

    /** The request body of one round trip. */
    fun request(turn: Turn, tools: JsonArray, messages: List<JsonObject>): JsonObject = buildJsonObject {
        put("model", config.model ?: DEFAULT_MODEL)
        put("max_tokens", MAX_TOKENS)
        put("system", AgentPrompt.system(turn))
        put("tools", tools)
        put("messages", JsonArray(messages))
    }

    override suspend fun run(turn: Turn, emit: suspend (BrainEvent) -> Unit): String {
        val key = config.anthropicKey ?: throw BrainFailure("ANTHROPIC_API_KEY is not set on the server")
        val tools = tools()
        val messages = mutableListOf<JsonObject>(buildJsonObject { put("role", "user"); put("content", AgentPrompt.user(turn)) })
        val reply = StringBuilder()
        repeat(config.maxTurns) {
            val resp = http.post("${config.anthropicUrl}/v1/messages") {
                header("x-api-key", key)
                header("anthropic-version", API_VERSION)
                contentType(ContentType.Application.Json)
                setBody(request(turn, tools, messages).toString())
            }
            val text = resp.bodyAsText()
            if (!resp.status.isSuccess()) {
                val msg = runCatching { Json.parseToJsonElement(text).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content }.getOrNull()
                throw BrainFailure("The Anthropic API refused the request (${resp.status.value}${msg?.let { ": $it" } ?: ""})")
            }
            val body = Json.parseToJsonElement(text).jsonObject
            val content = body["content"]?.jsonArray ?: JsonArray(emptyList())
            messages += buildJsonObject { put("role", "assistant"); put("content", content) }
            val results = mutableListOf<JsonElement>()
            for (b in content) {
                val block = b.jsonObject
                when (block["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> block["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { t ->
                        val piece = (if (reply.isEmpty()) "" else "\n\n") + t
                        reply.append(piece)
                        emit(BrainEvent.Text(piece))
                    }
                    "tool_use" -> {
                        val name = block["name"]!!.jsonPrimitive.content
                        emit(BrainEvent.Tool(name))
                        val out = mcp.handle(rpc("tools/call", buildJsonObject { put("name", name); put("arguments", block["input"] ?: JsonObject(emptyMap())) }),
                            TimelineMcp.Caller(turnId = turn.turnId, sessionKey = "turn:${turn.turnId}"))
                        val result = out?.get("result")?.jsonObject
                        val outText = result?.get("content")?.jsonArray?.joinToString("\n") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                            ?: out?.get("error")?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull ?: "Failed"
                        results += buildJsonObject {
                            put("type", "tool_result"); put("tool_use_id", block["id"]!!)
                            put("content", outText)
                            if (result?.get("isError")?.jsonPrimitive?.booleanOrNull == true || out?.get("error") != null) put("is_error", true)
                        }
                    }
                }
            }
            if (results.isEmpty() || body["stop_reason"]?.jsonPrimitive?.contentOrNull != "tool_use") return reply.toString()
            messages += buildJsonObject { put("role", "user"); put("content", JsonArray(results)) }
        }
        throw BrainFailure("The agent used all its steps for this message")
    }

    private fun rpc(method: String, params: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0"); put("id", 1); put("method", method); put("params", params)
    }
}
