package app.clapchat.server

import app.clapchat.server.agent.ChangeLog
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToLong

/**
 * The project timeline as an MCP server (Streamable HTTP, JSON replies), so any agent can read and edit
 * it. Edits go through the same [TimelineOps] the app uses and bump the project revision; the app picks
 * them up and can undo them like its own.
 */
class TimelineMcp(private val store: Store, private val changes: ChangeLog? = null) {

    /**
     * Who is calling: the chat turn from the [app.clapchat.shared.api.ApiPaths.TURN] header (the in-app
     * agent sends it), and the MCP session or, without one, the caller's token, to group an outside
     * client's writes into turns.
     */
    data class Caller(val turnId: String? = null, val sessionKey: String = "default")

    private data class Tool(val name: String, val description: String, val params: List<Param>, val run: suspend (JsonObject, Caller) -> JsonElement)
    private data class Param(val name: String, val type: String, val description: String, val required: Boolean = true, val enum: List<String>? = null)

    // Declared before [tools], which reads it while initialising.
    private val project = Param("projectId", "string", "Project id from list_projects")

    private val tools: List<Tool> = listOf(
        Tool("list_projects", "List Clapchat projects, newest first.", emptyList()) { _, caller ->
            val only = scope(caller)
            buildJsonArray {
                store.projects().filter { only == null || it.id == only }.sortedByDescending { it.updatedAt }.forEach { p ->
                    add(buildJsonObject { put("id", p.id); put("name", p.name); put("durationSeconds", sec(TimelineOps.totalDurationUs(p))); put("revision", p.revision) })
                }
            }
        },
        Tool("read_timeline", "Read a project's timeline: clips in order with start, length, speed, volume and transition; text layers; music; sounds (voice-overs and sound taken out of clips); format. Times in seconds.",
            listOf(project)) { a, caller -> describe(load(a, caller)) },
        edit("split_at", "Split the clip under a time on the timeline into two.", listOf(Param("seconds", "number", "Timeline time of the cut"))) { p, a ->
            TimelineOps.split(p, us(a.num("seconds")))
        },
        edit("extract_audio", "Take a clip's sound out to a sound of its own under it (same place, length and speed) and mute the clip, so the sound can be moved, cut or deleted alone.",
            listOf(Param("clipId", "string", "Clip id; a video with sound that is not muted"))) { p, a ->
            require(TimelineOps.canExtractAudio(p, a.str("clipId"))) { "That clip has no sound to take out (a photo, a silent or muted clip, or an unknown id)." }
            TimelineOps.extractAudio(p, a.str("clipId"))
        },
        edit("delete_item", "Delete a clip, text layer, music or sound by id.", listOf(Param("itemId", "string", "Id from read_timeline"))) { p, a ->
            TimelineOps.delete(p, a.str("itemId"))
        },
        edit("move_clip", "Move a clip to a new position in the sequence (0 = first).",
            listOf(Param("clipId", "string", "Clip id"), Param("toIndex", "integer", "New position"))) { p, a ->
            val from = TimelineOps.clips(p).indexOfFirst { it.id == a.str("clipId") }
            TimelineOps.moveClip(p, from, a.int("toIndex"))
        },
        edit("trim_clip", "Set which part of the source a clip plays, in source seconds.",
            listOf(Param("clipId", "string", "Clip id"), Param("sourceInSeconds", "number", "Start in the source"), Param("sourceOutSeconds", "number", "End in the source"))) { p, a ->
            TimelineOps.trimClip(p, a.str("clipId"), us(a.num("sourceInSeconds")), us(a.num("sourceOutSeconds")))
        },
        edit("set_clip_speed", "Set a clip's speed, 0.25 to 4.", listOf(Param("clipId", "string", "Clip id"), Param("speed", "number", "Speed factor"))) { p, a ->
            TimelineOps.setSpeed(p, a.str("clipId"), a.num("speed"))
        },
        edit("set_volume", "Set the volume (0 to 2) and/or mute of a clip, the music or a sound.",
            listOf(Param("itemId", "string", "Clip, music or sound id"), Param("volume", "number", "Volume, 1 = original", required = false), Param("muted", "boolean", "Mute", required = false))) { p, a ->
            var next = p
            a.numOrNull("volume")?.let { next = TimelineOps.setVolume(next, a.str("itemId"), it) }
            a["muted"]?.jsonPrimitive?.booleanOrNull?.let { next = TimelineOps.setMuted(next, a.str("itemId"), it) }
            next
        },
        edit("set_transition", "Set the transition from a clip into the next one.",
            listOf(Param("clipId", "string", "Outgoing clip id"), Param("kind", "string", "Transition", enum = TransitionKind.entries.map { it.name.lowercase() }),
                Param("seconds", "number", "Length, 0.1 to 2", required = false))) { p, a ->
            val kind = TransitionKind.entries.firstOrNull { it.name.equals(a.str("kind"), true) } ?: throw IllegalArgumentException("Unknown transition ${a.str("kind")}")
            TimelineOps.setTransition(p, a.str("clipId"), kind, us(a.numOrNull("seconds") ?: 0.5))
        },
        edit("add_text", "Add a text layer.", listOf(Param("text", "string", "The text"), Param("startSeconds", "number", "When it appears", required = false))) { p, a ->
            TimelineOps.addText(p, a.str("text"), us(a.numOrNull("startSeconds") ?: 0.0))
        },
        edit("update_text", "Change a text layer: text, timing, position (0..1 of the frame) or size (fraction of the height).",
            listOf(Param("itemId", "string", "Text id"), Param("text", "string", "New text", false), Param("startSeconds", "number", "Start", false),
                Param("durationSeconds", "number", "Length", false), Param("x", "number", "Centre x, 0..1", false), Param("y", "number", "Centre y, 0..1", false),
                Param("size", "number", "Font size as a fraction of the height", false))) { p, a ->
            TimelineOps.updateText(p, a.str("itemId")) { t ->
                t.copy(
                    text = a["text"]?.jsonPrimitive?.contentOrNull ?: t.text,
                    startUs = a.numOrNull("startSeconds")?.let(::us) ?: t.startUs,
                    durationUs = a.numOrNull("durationSeconds")?.let(::us) ?: t.durationUs,
                    transform = t.transform.copy(x = a.numOrNull("x") ?: t.transform.x, y = a.numOrNull("y") ?: t.transform.y),
                    style = t.style.copy(size = a.numOrNull("size") ?: t.style.size),
                )
            }
        },
        edit("set_format", "Set the output format.", listOf(Param("format", "string", "Aspect ratio", enum = AspectFormat.entries.map { it.label }))) { p, a ->
            val f = AspectFormat.entries.firstOrNull { it.label == a.str("format") } ?: throw IllegalArgumentException("Unknown format")
            TimelineOps.setFormat(p, f)
        },
    )

    private fun edit(name: String, description: String, params: List<Param>, change: (Project, JsonObject) -> Project) =
        Tool(name, "$description Returns the updated timeline.", listOf(project) + params) { a, caller ->
            val id = a.str("projectId")
            val before = load(a, caller)
            val saved = store.updateProject(id) { change(it, a) } ?: throw IllegalArgumentException("Project not found")
            if (saved.revision != before.revision) changes?.recordAgent(id, saved.revision, changes.turnFor(caller.turnId, caller.sessionKey), name)
            describe(saved)
        }

    /** The one project a chat turn may touch; null for outside clients, which see every project. */
    private fun scope(caller: Caller): String? = caller.turnId?.let { changes?.chatTurnProject(it) }

    private fun load(a: JsonObject, caller: Caller): Project {
        val id = a.str("projectId")
        scope(caller)?.let { if (it != id) throw IllegalArgumentException("This chat edits only project $it") }
        return store.project(id) ?: throw IllegalArgumentException("Project not found: $id")
    }

    /** Handles one JSON-RPC message; returns null for notifications. */
    suspend fun handle(message: JsonObject, caller: Caller = Caller()): JsonObject? {
        val id = message["id"] ?: return null
        val method = message["method"]?.jsonPrimitive?.contentOrNull
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        return when (method) {
            "initialize" -> result(id) {
                put("protocolVersion", params["protocolVersion"]?.jsonPrimitive?.contentOrNull ?: "2025-03-26")
                putJsonObject("capabilities") { putJsonObject("tools") { put("listChanged", false) } }
                putJsonObject("serverInfo") { put("name", "clapchat"); put("version", Version.current) }
                put("instructions", "Clapchat timeline. Call list_projects, then read_timeline before editing. Times are in seconds. " +
                    "Each edit is saved at once and shows up in the phone app, where the user can undo it.")
            }
            "ping" -> result(id) { }
            "tools/list" -> result(id) {
                putJsonArray("tools") {
                    tools.forEach { t ->
                        add(buildJsonObject {
                            put("name", t.name); put("description", t.description)
                            putJsonObject("inputSchema") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    t.params.forEach { p ->
                                        putJsonObject(p.name) {
                                            put("type", p.type); put("description", p.description)
                                            p.enum?.let { e -> putJsonArray("enum") { e.forEach { add(JsonPrimitive(it)) } } }
                                        }
                                    }
                                }
                                putJsonArray("required") { t.params.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } }
                            }
                        })
                    }
                }
            }
            "tools/call" -> {
                val name = params["name"]?.jsonPrimitive?.contentOrNull
                val tool = tools.firstOrNull { it.name == name } ?: return error(id, -32602, "Unknown tool: $name")
                val out = runCatching { tool.run(params["arguments"] as? JsonObject ?: JsonObject(emptyMap()), caller) }
                result(id) {
                    putJsonArray("content") {
                        add(buildJsonObject { put("type", "text"); put("text", out.getOrNull()?.toString() ?: (out.exceptionOrNull()?.message ?: "Failed")) })
                    }
                    put("isError", out.isFailure)
                }
            }
            else -> error(id, -32601, "Method not found: $method")
        }
    }

    private fun result(id: JsonElement, build: JsonObjectBuilder.() -> Unit) =
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", buildJsonObject(build)) }

    private fun error(id: JsonElement, code: Int, msg: String) =
        buildJsonObject { put("jsonrpc", "2.0"); put("id", id); putJsonObject("error") { put("code", code); put("message", msg) } }

    private fun describe(p: Project): JsonObject = buildJsonObject {
        put("projectId", p.id); put("name", p.name); put("revision", p.revision); put("format", p.format.label)
        put("durationSeconds", sec(TimelineOps.totalDurationUs(p)))
        var t = 0L
        putJsonArray("clips") {
            TimelineOps.clips(p).forEachIndexed { i, c: Clip ->
                add(buildJsonObject {
                    put("index", i); put("id", c.id); put("media", TimelineOps.asset(p, c.assetId)?.name ?: c.assetId)
                    put("startSeconds", sec(t)); put("durationSeconds", sec(c.durationUs))
                    put("sourceInSeconds", sec(c.sourceInUs)); put("sourceOutSeconds", sec(c.sourceOutUs))
                    put("speed", c.speed); put("volume", c.volume); put("muted", c.muted)
                    put("transitionToNext", c.transitionOut?.let { tr -> buildJsonObject { put("kind", tr.kind.name.lowercase()); put("seconds", sec(tr.durationUs)) } } ?: JsonNull)
                })
                t += c.durationUs
            }
        }
        putJsonArray("texts") {
            TimelineOps.textItems(p).forEach { x ->
                add(buildJsonObject {
                    put("id", x.id); put("text", x.text); put("startSeconds", sec(x.startUs)); put("durationSeconds", sec(x.durationUs))
                    put("x", x.transform.x); put("y", x.transform.y); put("size", x.style.size)
                })
            }
        }
        put("music", TimelineOps.music(p)?.let { m ->
            buildJsonObject { put("id", m.id); put("media", TimelineOps.asset(p, m.assetId)?.name ?: m.assetId); put("volume", m.volume); put("muted", m.muted) }
        } ?: JsonNull)
        putJsonArray("sounds") {
            TimelineOps.sounds(p).forEach { s ->
                add(buildJsonObject {
                    put("id", s.id); put("kind", when (s.role) { AudioRole.Voice -> "voice-over"; AudioRole.Extracted -> "sound from a clip"; AudioRole.Music -> "music"; AudioRole.Effect -> "sound effect" })
                    put("media", TimelineOps.asset(p, s.assetId)?.name ?: s.assetId)
                    put("startSeconds", sec(s.startUs)); put("durationSeconds", sec(s.durationUs)); put("speed", s.speed)
                    put("volume", s.volume); put("muted", s.muted); put("duckUnderVoice", s.duckUnderVoice)
                })
            }
        }
    }

    private fun sec(us: Long) = (us / 1000.0).roundToLong() / 1000.0
    private fun us(s: Double) = (s * 1_000_000).roundToLong()
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Missing '$k'")
    private fun JsonObject.num(k: String) = numOrNull(k) ?: throw IllegalArgumentException("Missing number '$k'")
    private fun JsonObject.numOrNull(k: String) = this[k]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull ?: throw IllegalArgumentException("Missing integer '$k'")
}
