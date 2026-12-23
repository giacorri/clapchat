package app.clapchat.server

import app.clapchat.server.agent.ChangeLog
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Item
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import kotlinx.serialization.json.JsonArray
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
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.ProjectJson
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.SpeedCurve
import app.clapchat.shared.model.SpeedPoint
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.Subject
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.ToolState
import kotlinx.serialization.json.buildJsonArray

/**
 * The project timeline as an MCP server (Streamable HTTP, JSON replies), so any agent can read and edit
 * it. Edits go through the same [TimelineOps] the app uses and bump the project revision; the app picks
 * them up and can undo them like its own.
 */
class TimelineMcp(
    private val store: Store,
    private val changes: ChangeLog? = null,
    private val stickers: Stickers? = null,
    private val jobs: app.clapchat.server.tools.ToolService? = null,
) {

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
        Tool("read_timeline", "Read a project's timeline: clips in order with number (what the app shows on the clip and people call it by, from 1), start, length, speed, volume and transition; text layers; music; sounds (voice-overs and sound taken out of clips); format. Times in seconds.",
            listOf(project)) { a, caller -> describe(load(a, caller)) },
        edit("split_at", "Split the clip under a time on the timeline into two.", listOf(Param("seconds", "number", "Timeline time of the cut"))) { p, a ->
            TimelineOps.split(p, us(a.num("seconds")))
        },
        edit("extract_audio", "Take a clip's sound out to a sound of its own under it (same place, length and speed) and mute the clip, so the sound can be moved, cut or deleted alone.",
            listOf(Param("clipId", "string", "Clip id; a video with sound that is not muted"))) { p, a ->
            require(TimelineOps.canExtractAudio(p, a.str("clipId"))) { "That clip has no sound to take out (a photo, a silent or muted clip, or an unknown id)." }
            TimelineOps.extractAudio(p, a.str("clipId"))
        },
        Tool("stabilize_clip", "Steady a shaky video clip or overlay (the server makes a stabilized copy, which can take a minute; 'off' puts its own file back). " +
            "'subject' keeps one thing in the same place while the rest moves around it: give its box on the source picture (left, top, right, bottom, 0 to 1) and when it is there. " +
            "A removed background is kept. Returns the updated timeline.",
            listOf(project, Param("clipId", "string", "Clip or overlay id"), Param("level", "string", "How firmly to hold the camera still", enum = LEVEL_NAMES.keys.toList()),
                Param("left", "number", "Subject's left edge, 0 to 1, for 'subject'", false), Param("top", "number", "Subject's top edge, 0 to 1", false),
                Param("right", "number", "Subject's right edge, 0 to 1", false), Param("bottom", "number", "Subject's bottom edge, 0 to 1", false),
                Param("sourceSeconds", "number", "Time in the clip's source at which the box is right", false))) { a, caller ->
            val level = LEVEL_NAMES[a.str("level")] ?: throw IllegalArgumentException("Unknown level")
            val subject = if (level != StabilizeLevel.Subject) null else Subject(Crop(a.num("left"), a.num("top"), a.num("right"), a.num("bottom")), us(a.num("sourceSeconds")))
            fix(a, caller, "stabilize_clip", ToolKind.Stabilize) { it.copy(stabilize = level, subject = subject) }
        },
        Tool("remove_background", "Cut the person, or whatever stands still, out of a video clip or overlay, over a transparent ('clear': what is under it shows, black on the main track), " +
            "blurred or coloured background; 'off' puts the background back. keep 'still' suits a shot from a fixed camera, or one stabilized on a subject, with a background that moves " +
            "(a toy on a dashboard with the road behind the glass): everything that does not move stays, misted glass half clear. Takes a minute or two. Stabilization is kept. Returns the updated timeline.",
            listOf(project, Param("clipId", "string", "Clip or overlay id"), Param("background", "string", "What goes behind what is kept", enum = BACKDROP_NAMES.keys.toList()),
                Param("keep", "string", "What stays: the person, or what stands still; as it is when left out (person at first)", false, enum = KEEP_NAMES.keys.toList()),
                Param("color", "string", "#RRGGBB for 'color'", false))) { a, caller ->
            val backdrop = BACKDROP_NAMES[a.str("background")] ?: throw IllegalArgumentException("Unknown background")
            val keep = a["keep"]?.jsonPrimitive?.contentOrNull?.let { KEEP_NAMES[it] ?: throw IllegalArgumentException("keep is 'person' or 'still'") }
            val color = a["color"]?.jsonPrimitive?.contentOrNull
            if (color != null && !PictureFixes.isColor(color)) throw IllegalArgumentException("color must be #RRGGBB")
            fix(a, caller, "remove_background", ToolKind.RemoveBackground) { it.copy(backdrop = backdrop, color = color ?: it.color, keep = keep ?: it.keep) }
        },
        Tool("reframe_clips", "Frame video clips on the main person in them, for clips wider or taller than the project's format (a 3:4 or 16:9 clip in a 9:16 project): " +
            "the view follows the person slowly, and holds still on the best view when nobody is there. Replaces the clips' position and zoom; one edit the user can undo. " +
            "A clip takes a few seconds, so send long lists in groups of about 20. Clips that already fit, photos and turned clips are left as they are. " +
            "Returns what was done, the clips skipped and why, and the updated timeline.",
            listOf(project, Param("clipIds", "array", "Clip ids; one or more"))) { a, caller ->
            val ids = (a["clipIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().distinct()
            if (ids.isEmpty()) throw IllegalArgumentException("Missing 'clipIds': a list of clip ids from read_timeline")
            val (result, timeline) = runTool(a, caller, "reframe_clips", ToolRequest(ToolKind.Reframe, clipIds = ids), "reframe clips", ::stillFramed)
            buildJsonObject {
                put("summary", result.summary)
                putJsonArray("reframed") { (result.reframe.keys + result.reframeY.keys).forEach { add(JsonPrimitive(it)) } }
                putJsonObject("skipped") { result.skipped.forEach { (id, why) -> put(id, why) } }
                put("timeline", timeline)
            }
        },
        edit("delete_item", "Delete a clip, text layer, sticker, effect, music or sound by id.", listOf(Param("itemId", "string", "Id from read_timeline"))) { p, a ->
            TimelineOps.delete(p, a.item(p).id)
        },
        edit("move_clip", "Move a clip to a new position in the sequence (0 = first).",
            listOf(Param("clipId", "string", "Clip id"), Param("toIndex", "integer", "New position"))) { p, a ->
            val from = TimelineOps.clips(p).indexOf(a.clip(p))
            TimelineOps.moveClip(p, from, a.int("toIndex"))
        },
        edit("trim_clip", "Set which part of the source a clip plays, in source seconds.",
            listOf(Param("clipId", "string", "Clip id"), Param("sourceInSeconds", "number", "Start in the source"), Param("sourceOutSeconds", "number", "End in the source"))) { p, a ->
            TimelineOps.trimClip(p, a.clip(p).id, us(a.num("sourceInSeconds")), us(a.num("sourceOutSeconds")))
        },
        edit("set_clip_length", "Set how long a clip lasts on the timeline by moving its end; a video cannot outlast its file.",
            listOf(Param("clipId", "string", "Clip id"), Param("seconds", "number", "Length on the timeline"))) { p, a ->
            TimelineOps.setClipLength(p, a.clip(p).id, us(a.num("seconds")))
        },
        Tool("list_media", "List the videos, photos and sounds a project can use (assetId, name, kind, length): its own and the others on the server, for insert_clip and replace_clip.",
            listOf(project)) { a, caller ->
            val p = load(a, caller)
            buildJsonArray { media(p, caller).forEach { m -> add(describe(m, inProject = TimelineOps.asset(p, m.id) != null)) } }
        },
        Tool("insert_clip", "Add a video or photo to the sequence as a new clip. Returns the updated timeline.",
            listOf(project, Param("assetId", "string", "Id from list_media"), Param("toIndex", "integer", "Position in the sequence, 0 = first (default: last)", false),
                Param("sourceInSeconds", "number", "Start in the source (default 0)", false),
                Param("sourceOutSeconds", "number", "End in the source (default: its end, a photo 3 s)", false))) { a, caller ->
            change(a, caller, "insert_clip") { p ->
                TimelineOps.insertClip(p, picture(p, a, caller), a["toIndex"]?.let { a.int("toIndex") }, us(a.numOrNull("sourceInSeconds") ?: 0.0), a.numOrNull("sourceOutSeconds")?.let(::us))
            }
        },
        Tool("replace_clip", "Show another video or photo in a clip's place, keeping its position, length, speed, volume, look and transition (a shorter video ends sooner). Returns the updated timeline.",
            listOf(project, Param("clipId", "string", "Clip id"), Param("assetId", "string", "Id from list_media"),
                Param("sourceInSeconds", "number", "Start in the new source (default: the same time as before when the new file is long enough, else 0)", false))) { a, caller ->
            change(a, caller, "replace_clip") { p ->
                TimelineOps.swapClipMedia(p, a.clip(p).id, picture(p, a, caller), a.numOrNull("sourceInSeconds")?.let(::us))
            }
        },
        edit("set_clip_speed", "Set one speed for a whole clip, 0.25 to 4; it takes a speed curve away.", listOf(Param("clipId", "string", "Clip id"), Param("speed", "number", "Speed factor"))) { p, a ->
            TimelineOps.setSpeed(p, a.clip(p).id, a.num("speed"))
        },
        edit("set_speed_curve", "Make a video clip's speed change along it (speed ramp): a ready-made curve, or points of your own. Its sound follows, or mute the clip.",
            listOf(Param("clipId", "string", "Clip id"), Param("preset", "string", "Ready-made curve over the whole clip", false, enum = CURVE_NAMES.keys.toList()),
                Param("points", "string", "Your own curve: 2 to ${Limits.MAX_CURVE_POINTS} 'sourceSeconds:speed' pairs, e.g. '0:1, 1.5:4, 2:0.4, 3:1'; speeds ${Limits.MIN_CURVE_SPEED} to ${Limits.MAX_CURVE_SPEED}, times in the clip's source", false))) { p, a ->
            val c = a.clip(p)
            require(TimelineOps.asset(p, c.assetId)?.kind == MediaKind.Video) { "Only a video clip can have a speed curve" }
            val preset = a["preset"]?.jsonPrimitive?.contentOrNull?.let { CURVE_NAMES[it] ?: throw IllegalArgumentException("Unknown curve") }
            val points = a["points"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            require((preset == null) != (points == null)) { "Give either preset or points" }
            TimelineOps.setSpeedCurve(p, c.id, preset?.curve(c.sourceInUs, c.sourceOutUs) ?: SpeedCurve(points!!.split(',').map { pair ->
                val (at, v) = pair.split(':').mapNotNull { it.trim().toDoubleOrNull() }.takeIf { it.size == 2 } ?: throw IllegalArgumentException("points must look like '0:1, 1.5:4'")
                SpeedPoint(us(at), SpeedCurve.clamp(v))
            }))
        },
        edit("set_volume", "Set the volume (0 to 2) and/or mute of a clip, the music or a sound.",
            listOf(Param("itemId", "string", "Clip, music or sound id"), Param("volume", "number", "Volume, 1 = original", required = false), Param("muted", "boolean", "Mute", required = false))) { p, a ->
            val id = a.item(p).id
            var next = p
            a.numOrNull("volume")?.let { next = TimelineOps.setVolume(next, id, it) }
            a["muted"]?.jsonPrimitive?.booleanOrNull?.let { next = TimelineOps.setMuted(next, id, it) }
            next
        },
        edit("set_transition", "Set the transition from a clip into the next one.",
            listOf(Param("clipId", "string", "Outgoing clip id"), Param("kind", "string", "Transition", enum = TransitionKind.entries.map { it.name.lowercase() }),
                Param("seconds", "number", "Length, 0.1 to 2", required = false))) { p, a ->
            val kind = TransitionKind.entries.firstOrNull { it.name.equals(a.str("kind"), true) } ?: throw IllegalArgumentException("Unknown transition ${a.str("kind")}")
            TimelineOps.setTransition(p, a.clip(p).id, kind, us(a.numOrNull("seconds") ?: 0.5))
        },
        edit("add_text", "Add a text layer; it takes the look of the last text added.", listOf(Param("text", "string", "The text"), Param("startSeconds", "number", "When it appears", required = false),
            Param("durationSeconds", "number", "How long it stays (default 3)", false)) + textPlace) { p, a ->
            val added = TimelineOps.addText(p, a.str("text"), us(a.numOrNull("startSeconds") ?: 0.0))
            placeText(added, TimelineOps.textItems(added).last().id, a)
        },
        edit("update_text", "Change a text layer: text, timing, position (0..1 of the frame) or size (fraction of the height).",
            listOf(Param("itemId", "string", "Text id"), Param("text", "string", "New text", false), Param("startSeconds", "number", "Start", false),
                Param("durationSeconds", "number", "Length", false)) + textPlace) { p, a ->
            require(a.item(p) is TextItem) { "${a.str("itemId")} is not a text" }
            placeText(p, a.str("itemId"), a)
        },
        Tool("list_stickers", "List the built-in stickers (id, title, category, search words) to use with add_sticker.", emptyList()) { _, _ ->
            buildJsonArray {
                stickers?.items().orEmpty().forEach { st ->
                    add(buildJsonObject { put("id", st.id); put("title", st.title); put("category", st.category); putJsonArray("tags") { st.tags.forEach { add(JsonPrimitive(it)) } } })
                }
            }
        },
        Tool("add_sticker", "Add a built-in sticker above the video. Position is its centre as 0..1 of the frame; scale 1 fits it inside the frame " +
            "(a small sticker is about 0.3, a frame sticker 1). Returns the updated timeline.",
            listOf(project, Param("stickerId", "string", "Id from list_stickers"), Param("startSeconds", "number", "When it appears", false),
                Param("durationSeconds", "number", "How long it stays (default 3)", false)) + stickerLook) { a, caller ->
            val st = stickers ?: throw IllegalArgumentException("This server has no stickers")
            val info = st.items().firstOrNull { it.id == a.str("stickerId") } ?: throw IllegalArgumentException("Unknown sticker; see list_stickers")
            val asset = st.asset(info.id)?.takeIf { it.state == AssetState.Ready } ?: throw IllegalArgumentException("The sticker could not be prepared")
            val ref = AssetRef(asset.id, asset.name, MediaKind.Image, 0, asset.width, asset.height)
            change(a, caller, "add_sticker") { p ->
                val added = TimelineOps.addSticker(p, ref, us(a.numOrNull("startSeconds") ?: 0.0), info.id, info.title, app.clapchat.shared.model.StickerItem.startScale(info.category))
                val item = TimelineOps.stickers(added).last()
                lookSticker(TimelineOps.placeLayer(added, item.id, item.startUs, a.numOrNull("durationSeconds")?.let(::us) ?: item.durationUs), item.id, a)
            }
        },
        edit("update_sticker", "Change a sticker: timing, position, size, turn, opacity or how it arrives and leaves.",
            listOf(Param("itemId", "string", "Sticker id"), Param("startSeconds", "number", "Start", false), Param("durationSeconds", "number", "Length", false)) + stickerLook) { p, a ->
            val s0 = TimelineOps.stickers(p).firstOrNull { it.id == a.str("itemId") } ?: throw IllegalArgumentException("Unknown sticker")
            lookSticker(TimelineOps.placeLayer(p, s0.id, a.numOrNull("startSeconds")?.let(::us) ?: s0.startUs, a.numOrNull("durationSeconds")?.let(::us) ?: s0.durationUs), s0.id, a)
        },
        edit("add_effect", "Add a video effect over a stretch of time; it changes the video under it (not texts or stickers).",
            listOf(Param("kind", "string", "Effect", enum = FX_NAMES.keys.toList()), Param("startSeconds", "number", "Start", false),
                Param("durationSeconds", "number", "Length (default 2, a flash 0.6)", false), Param("intensity", "number", "0..1 (default: the last effect's)", false))) { p, a ->
            val kind = FX_NAMES[a.str("kind")] ?: throw IllegalArgumentException("Unknown effect")
            val added = TimelineOps.addFx(p, kind, us(a.numOrNull("startSeconds") ?: 0.0), a.numOrNull("durationSeconds")?.let(::us))
            val fx = TimelineOps.fxItems(added).last()
            a.numOrNull("intensity")?.let { v -> TimelineOps.updateFx(added, fx.id) { it.copy(intensity = v) } } ?: added
        },
        edit("update_effect", "Change a video effect: kind, timing or intensity.",
            listOf(Param("itemId", "string", "Effect id"), Param("kind", "string", "Effect", false, enum = FX_NAMES.keys.toList()), Param("startSeconds", "number", "Start", false),
                Param("durationSeconds", "number", "Length", false), Param("intensity", "number", "0..1", false))) { p, a ->
            TimelineOps.updateFx(p, a.item(p).id) { f ->
                f.copy(kind = a["kind"]?.jsonPrimitive?.contentOrNull?.let { FX_NAMES[it] ?: throw IllegalArgumentException("Unknown effect") } ?: f.kind,
                    startUs = a.numOrNull("startSeconds")?.let(::us) ?: f.startUs, durationUs = a.numOrNull("durationSeconds")?.let(::us) ?: f.durationUs,
                    intensity = a.numOrNull("intensity") ?: f.intensity)
            }
        },
        edit("set_format", "Set the output format.", listOf(Param("format", "string", "Aspect ratio", enum = AspectFormat.entries.map { it.label }))) { p, a ->
            val f = AspectFormat.entries.firstOrNull { it.label == a.str("format") } ?: throw IllegalArgumentException("Unknown format")
            TimelineOps.setFormat(p, f)
        },
    )

    private fun edit(name: String, description: String, params: List<Param>, change: (Project, JsonObject) -> Project) =
        Tool(name, "$description Returns the updated timeline.", listOf(project) + params) { a, caller -> change(a, caller, name) { change(it, a) } }

    private suspend fun change(a: JsonObject, caller: Caller, name: String, f: (Project) -> Project): JsonElement {
        val id = a.str("projectId")
        load(a, caller)
        // Read under the store's lock: the app may save between a read here and the edit.
        var before = 0L
        val saved = store.updateProject(id) { before = it.revision; f(it) } ?: throw IllegalArgumentException("Project not found")
        if (saved.revision != before) changes?.recordAgent(id, saved.revision, changes.turnFor(caller.turnId, caller.sessionKey), name)
        return describe(saved)
    }

    private val textPlace get() = listOf(
        Param("x", "number", "Centre x, 0..1", false), Param("y", "number", "Centre y, 0..1", false), Param("size", "number", "Font size as a fraction of the height", false),
    )

    private fun placeText(p: Project, id: String, a: JsonObject): Project = TimelineOps.updateText(p, id) { t ->
        t.copy(
            text = a["text"]?.jsonPrimitive?.contentOrNull ?: t.text,
            startUs = a.numOrNull("startSeconds")?.let(::us) ?: t.startUs,
            durationUs = a.numOrNull("durationSeconds")?.let(::us) ?: t.durationUs,
            transform = t.transform.copy(x = a.numOrNull("x") ?: t.transform.x, y = a.numOrNull("y") ?: t.transform.y),
            style = t.style.copy(size = a.numOrNull("size") ?: t.style.size),
        )
    }

    /**
     * What [caller] can put in [p]: the project's own media first, then every file ready on the server. A chat turn
     * works on one project, so it sees only that one's. Stickers and library pieces have tools of their own.
     */
    private fun media(p: Project, caller: Caller): List<AssetRef> {
        if (scope(caller) != null) return p.assets
        val own = p.assets.map { it.id }.toSet()
        return p.assets + store.assets().filter { it.asset.state == AssetState.Ready && it.asset.id !in own }
            .filterNot { r -> listOf(Stickers.assetId(""), Library.assetId("")).any { r.asset.id.startsWith(it) } }.map { it.ref() }
    }

    /** The media named by `assetId`, checked to have a picture. */
    private fun picture(p: Project, a: JsonObject, caller: Caller): AssetRef {
        val id = a.str("assetId")
        val m = media(p, caller).firstOrNull { it.id == id } ?: throw IllegalArgumentException("No media with id $id ready to use; see list_media")
        require(m.kind != MediaKind.Audio) { "${m.name} is a sound: a clip needs a video or a photo" }
        return m
    }

    private fun describe(m: AssetRef, inProject: Boolean) = buildJsonObject {
        put("assetId", m.id); put("name", m.name); put("kind", m.kind.name.lowercase())
        if (m.kind != MediaKind.Image) put("durationSeconds", sec(m.durationUs))
        put("width", m.width); put("height", m.height); put("hasAudio", m.hasAudio); put("inProject", inProject)
    }

    private val stickerLook get() = listOf(
        Param("x", "number", "Centre x, 0..1", false), Param("y", "number", "Centre y, 0..1", false), Param("scale", "number", "Size, 1 fits the frame", false),
        Param("rotation", "number", "Turn in degrees", false), Param("opacity", "number", "0..1", false),
        Param("motionIn", "string", "How it arrives", false, enum = MOTION_NAMES.keys.toList()), Param("motionOut", "string", "How it leaves", false, enum = MOTION_NAMES.keys.toList()),
    )

    private fun lookSticker(p: Project, id: String, a: JsonObject): Project = TimelineOps.updateSticker(p, id) { s ->
        val t = s.transform
        s.copy(
            transform = t.copy(x = a.numOrNull("x") ?: t.x, y = a.numOrNull("y") ?: t.y, scale = a.numOrNull("scale") ?: t.scale,
                rotation = a.numOrNull("rotation") ?: t.rotation, opacity = a.numOrNull("opacity") ?: t.opacity),
            motionIn = a["motionIn"]?.jsonPrimitive?.contentOrNull?.let { MOTION_NAMES[it] ?: throw IllegalArgumentException("Unknown motion") } ?: s.motionIn,
            motionOut = a["motionOut"]?.jsonPrimitive?.contentOrNull?.let { MOTION_NAMES[it] ?: throw IllegalArgumentException("Unknown motion") } ?: s.motionOut,
        )
    }

    /** Runs a picture fix on the server, waits for it and applies it like the app does: one edit, undoable in the app. */
    private suspend fun fix(a: JsonObject, caller: Caller, name: String, tool: ToolKind, change: (PictureFix) -> PictureFix): JsonElement {
        val p = load(a, caller)
        val itemId = a.str("clipId")
        if (TimelineOps.item(p, itemId).let { it !is Clip && it !is app.clapchat.shared.model.OverlayItem }) throw IllegalArgumentException("No clip or overlay with id $itemId")
        val req = ToolRequest(tool, clipId = itemId, fix = change(PictureFixes.fixOf(p, itemId)).normalized())
        return runTool(a, caller, name, req, if (tool == ToolKind.Stabilize) "stabilize" else "remove backgrounds").second
    }

    /**
     * Runs a server tool, waits for it and applies its result as one edit, undoable in the app. [what] names it when this
     * server lacks it; [fit] drops from the result what no longer suits the project, which others may edit meanwhile.
     */
    private suspend fun runTool(a: JsonObject, caller: Caller, name: String, req: ToolRequest, what: String,
        fit: (before: Project, now: Project, ToolResult) -> ToolResult = { _, _, r -> r }): Pair<ToolResult, JsonElement> {
        val service = jobs ?: throw IllegalArgumentException("This server runs no tools")
        val p = load(a, caller)
        if (req.tool !in service.available()) throw IllegalArgumentException("This server cannot $what (see docs/SERVER.md)")
        var job = try { service.start(p, req) } catch (e: ApiFailure) { throw IllegalArgumentException(e.error.message) }
        val end = System.currentTimeMillis() + FIX_WAIT_MS
        while (job.state != ToolState.Done && job.state != ToolState.Failed) {
            if (System.currentTimeMillis() > end) { service.cancel(job.id); throw IllegalArgumentException("It took too long and was stopped") }
            kotlinx.coroutines.delay(500)
            job = store.tool(job.id) ?: throw IllegalArgumentException("The job disappeared")
        }
        val result = job.result ?: throw IllegalArgumentException(job.error?.message ?: "The tool failed")
        var applied = result
        val timeline = change(a, caller, name) { now -> applied = fit(p, now, result); TimelineOps.applyTool(now, req, applied) }
        return applied to timeline
    }

    /** Keeps the framing of the clips that still show what was looked at: a path made for other footage would aim at nothing. */
    private fun stillFramed(before: Project, now: Project, r: ToolResult): ToolResult {
        fun shown(p: Project, id: String) = TimelineOps.clips(p).firstOrNull { it.id == id }?.let { listOf(p.format, it.assetId, it.sourceInUs, it.sourceOutUs, it.speed, it.speedCurve, it.crop) }
        val changed = (r.reframe.keys + r.reframeY.keys).filter { shown(now, it) != shown(before, it) }
        if (changed.isEmpty()) return r
        return r.copy(
            reframe = r.reframe - changed.toSet(), reframeY = r.reframeY - changed.toSet(),
            skipped = r.skipped + changed.associateWith { if (shown(now, it) == null) "was deleted meanwhile" else "was changed meanwhile; call reframe_clips again" },
            summary = "${r.summary}; ${changed.size} of these changed meanwhile and left alone",
        )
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
                                            if (p.type == "array") putJsonObject("items") { put("type", "string") }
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
                    put("index", i); put("number", i + 1); put("id", c.id); put("assetId", c.assetId); put("media", TimelineOps.asset(p, c.assetId)?.name ?: c.assetId)
                    put("startSeconds", sec(t)); put("durationSeconds", sec(c.durationUs))
                    put("sourceInSeconds", sec(c.sourceInUs)); put("sourceOutSeconds", sec(c.sourceOutUs))
                    put("speed", Math.round(c.averageSpeed * 100) / 100.0); put("volume", c.volume); put("muted", c.muted)
                    c.speedCurve?.let { curve -> putJsonArray("speedCurve") { curve.points.forEach { pt -> add(buildJsonObject { put("sourceSeconds", sec(pt.atUs)); put("speed", pt.speed) }) } } }
                    PictureFixes.fixOf(p, c.id).let { f ->
                        put("stabilize", LEVEL_NAMES.entries.first { it.value == f.stabilize }.key)
                        put("background", BACKDROP_NAMES.entries.first { it.value == f.backdrop }.key + (f.color?.let { " $it" } ?: ""))
                        if (f.backdrop != Backdrop.Original) put("keep", KEEP_NAMES.entries.first { it.value == f.keep }.key)
                    }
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
        putJsonArray("stickers") {
            TimelineOps.stickers(p).forEach { st ->
                add(buildJsonObject {
                    put("id", st.id); put("sticker", st.stickerId ?: "picture from the phone"); put("startSeconds", sec(st.startUs)); put("durationSeconds", sec(st.durationUs))
                    put("x", st.transform.x); put("y", st.transform.y); put("scale", st.transform.scale); put("rotation", st.transform.rotation)
                    put("opacity", st.transform.opacity); put("motionIn", name(st.motionIn)); put("motionOut", name(st.motionOut))
                })
            }
        }
        putJsonArray("effects") {
            TimelineOps.fxItems(p).forEach { f ->
                add(buildJsonObject {
                    put("id", f.id); put("kind", name(f.kind)); put("startSeconds", sec(f.startUs)); put("durationSeconds", sec(f.durationUs)); put("intensity", f.intensity)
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

    private fun name(e: Enum<*>) = (FX_NAMES.entries.firstOrNull { it.value == e } ?: MOTION_NAMES.entries.first { it.value == e }).key

    private companion object {
        /** The names agents use: the document's own. */
        val FX_NAMES = VideoFx.entries.associateBy { ProjectJson.json.encodeToString(VideoFx.serializer(), it).trim('"') }
        val CURVE_NAMES = SpeedPreset.entries.associateBy { ProjectJson.json.encodeToString(SpeedPreset.serializer(), it).trim('"') }
        val MOTION_NAMES = StickerMotion.entries.associateBy { ProjectJson.json.encodeToString(StickerMotion.serializer(), it).trim('"') }
        val LEVEL_NAMES = StabilizeLevel.entries.associateBy { ProjectJson.json.encodeToString(StabilizeLevel.serializer(), it).trim('"') }
        /** Off is the document's "original": the background kept. */
        val BACKDROP_NAMES = Backdrop.entries.associateBy { if (it == Backdrop.Original) "off" else ProjectJson.json.encodeToString(Backdrop.serializer(), it).trim('"') }
        val KEEP_NAMES = Keep.entries.associateBy { ProjectJson.json.encodeToString(Keep.serializer(), it).trim('"') }
        const val FIX_WAIT_MS = 15 * 60_000L
    }

    private fun sec(us: Long) = (us / 1000.0).roundToLong() / 1000.0
    private fun us(s: Double) = (s * 1_000_000).roundToLong()
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("Missing '$k'")
    private fun JsonObject.num(k: String) = numOrNull(k) ?: throw IllegalArgumentException("Missing number '$k'")
    private fun JsonObject.numOrNull(k: String) = this[k]?.jsonPrimitive?.doubleOrNull
    /** The clip or item an edit names; an id that is gone (deleted in the app meanwhile) is an error, not a silent no-op. */
    private fun JsonObject.clip(p: Project): Clip = str("clipId").let { id -> TimelineOps.clips(p).firstOrNull { it.id == id } ?: throw IllegalArgumentException("No clip with id $id; call read_timeline again") }
    private fun JsonObject.item(p: Project): Item = str("itemId").let { id -> TimelineOps.item(p, id) ?: throw IllegalArgumentException("Nothing with id $id; call read_timeline again") }
    private fun JsonObject.int(k: String) = this[k]?.jsonPrimitive?.intOrNull ?: throw IllegalArgumentException("Missing integer '$k'")
}
