package app.clapchat.server.backend

import app.clapchat.server.Advance
import app.clapchat.server.OpenChatCutConfig
import app.clapchat.shared.api.BackendStatus
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.AudioItem
import app.clapchat.shared.model.SoundMix
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.FadeEffect
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.model.StickerMotions
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxItem
import app.clapchat.shared.model.VideoFxLook
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.min

/** What this adapter remembers per Clapchat project: the matching OpenChatCut project and imported media. */
@Serializable
data class OccLink(val occProjectId: String, val assets: Map<String, String> = emptyMap())

/**
 * Renders through OpenChatCut's external MCP endpoint (tested against v0.2.18).
 *
 * Each export opens a fresh MCP session, binds it to one OpenChatCut project per Clapchat project,
 * starts an offline edit session, rebuilds the timeline from scratch, renders it on the server and
 * finally commits the draft so the project can be opened on the desktop. Everything OpenChatCut-specific
 * lives in this file.
 */
class OpenChatCutBackend(
    private val config: OpenChatCutConfig,
    private val http: HttpClient,
    private val stateDir: Path,
) : EditingBackend {
    override val kind = "openchatcut"
    override val maxExportShortSide: Int get() = Limits.MAX_EXPORT_SHORT_SIDE
    private val log = LoggerFactory.getLogger(OpenChatCutBackend::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    private fun mcp(answerMs: Long? = config.stallSeconds * 1000) = McpClient(http, config.url + config.mcpPath, config.token, config.hostHeader, answerMs = answerMs)

    override suspend fun status(): BackendStatus {
        if (config.token.isNullOrBlank()) return BackendStatus(kind, false, "OPENCHATCUT_MCP_TOKEN is not set")
        if (config.mediaDir.isNullOrBlank()) return BackendStatus(kind, false, "OPENCHATCUT_MEDIA_DIR is not set")
        return try {
            val client = mcp(answerMs = null)
            client.initialize()
            val missing = REQUIRED_TOOLS - client.toolNames()
            if (missing.isNotEmpty()) BackendStatus(kind, false, "OpenChatCut is missing tools: ${missing.joinToString()}. Clapchat is tested with $TESTED_VERSION.")
            else BackendStatus(kind, true, "OpenChatCut reachable (tested with $TESTED_VERSION)")
        } catch (e: Exception) {
            BackendStatus(kind, false, "OpenChatCut not reachable at ${config.url}: ${e.message}")
        }
    }

    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult {
        val p = request.project
        val warnings = mutableListOf<String>()
        val fps = p.fps
        val (w, h) = p.format.size(1080)
        val client = mcp()
        try {
            progress(RenderProgress(0.02, "Connecting to OpenChatCut"))
            client.initialize()

            var link = loadLink(p.id)
            if (link == null || !projectExists(client, link.occProjectId)) link = createLink(client, p.id, p.name, w, h, fps)
            val target = client.call("target_project", buildJsonObject { put("projectId", link.occProjectId) })
            if (target["outcome"].str() == "rejected") {
                // A draft left behind by an interrupted export locks the project; a fresh one is equivalent.
                log.warn("OpenChatCut refused project {}: {}", link.occProjectId, target["message"].str())
                if (target["message"].str().orEmpty().contains("browser", true) && !target["message"].str().orEmpty().contains("offline", true)) throw projectOpen()
                link = createLink(client, p.id, p.name, w, h, fps)
                warnings += "The OpenChatCut project was locked by an unfinished session, so a new one was made."
                client.call("target_project", buildJsonObject { put("projectId", link.occProjectId) })
            }
            val occProject = link.occProjectId
            val tools = client.toolNames()
            if ("export_video" !in tools || "begin_edit_session" !in tools) throw projectOpen()

            val session = try {
                client.call("begin_edit_session", buildJsonObject {
                    put("clientName", "Clapchat"); put("approvalMode", "auto"); put("editorProjectId", occProject)
                })
            } catch (e: McpToolError) {
                if (LEASE_HINTS.any { it in e.message.orEmpty().lowercase() }) throw projectOpen() else throw e
            }
            val es = session["editSessionId"].str() ?: throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not start an edit session")
            fun args(build: JsonObjectBuilder.() -> Unit) = buildJsonObject { put("editSessionId", es); build() }

            try {
                progress(RenderProgress(0.06, "Importing media"))
                val occAssets = importAssets(client, ::args, p.id, link, request)

                progress(RenderProgress(0.12, "Building the timeline"))
                val map = p.format.size(1080).let { (width, height) -> OccMapping(width, height, fps) }
                val crossfades = CrossfadePlan.of(p, map, fps) { id -> occAssets.frames(id)?.let { it * fps / (occAssets.pool.fps ?: fps) } }
                suspend fun build(warnings: MutableList<String>) {
                    client.call("clear_timeline", args { })
                    client.call("set_aspect_ratio", args { put("ratio", p.format.label); put("fit", "contain") })
                    val tracks = ensureTracks(client, ::args, crossfades?.upperTracks ?: 0, overlayLayers(p).size, flashLayers(p).size, textLayers(p).size, stickerLayers(p).size, audioLayers(p).size)
                    buildTimeline(client, ::args, request, occAssets, tracks, map, crossfades, fps, warnings)
                }
                build(warnings)

                progress(RenderProgress(0.18, "Rendering"))
                if (request.is4K) enlarge(client, ::args, request)
                val path = export(client, ::args, request, progress)

                progress(RenderProgress(0.94, "Downloading the video"))
                download(path, request.output)

                // Commit the draft so the desktop editor shows what was exported; not needed for the file.
                try {
                    if (request.is4K) { shrink(client, ::args, request); build(mutableListOf()) }
                    client.call("review_edit_session", args { put("summary", "Timeline from the Clapchat app") })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnings += "The OpenChatCut project was not updated (${e.message}); the video is fine."
                    runCatching { client.call("discard_edit_session", args { }) }
                }
            } catch (e: Exception) {
                // Also on cancellation, so the draft does not lock the project for the next export.
                withContext(NonCancellable) { runCatching { client.call("discard_edit_session", args { }) } }
                throw e
            }
            return RenderResult(warnings)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackendException) {
            throw e
        } catch (e: McpToolError) {
            throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut refused '${e.tool}': ${e.message}", e)
        } catch (e: Exception) {
            if (e is IOException || e is UnresolvedAddressException)
                throw BackendException(ErrorCodes.BACKEND_UNAVAILABLE, "OpenChatCut could not be reached at ${config.url}: ${e.message}", e)
            log.error("Preparing the export for OpenChatCut failed", e)
            throw BackendException(ErrorCodes.INTERNAL, "The server failed while preparing this export: ${e.message}", e)
        }
    }

    private suspend fun createLink(client: McpClient, projectId: String, name: String, w: Int, h: Int, fps: Int): OccLink {
        val created = client.call("create_project", buildJsonObject {
            put("name", "Clapchat: $name")
            put("description", "Mirrored from the Clapchat app. Edits made here are overwritten by the next export from the phone.")
            put("compositionWidth", w); put("compositionHeight", h); put("fps", fps)
        })
        val link = OccLink(created["id"].str() ?: throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not return a project id"))
        saveLink(projectId, link)
        return link
    }

    private fun projectOpen() = BackendException(
        ErrorCodes.BACKEND_PROJECT_OPEN,
        "This project is open in OpenChatCut in a browser, which locks it. Close that tab and export again.",
    )

    private suspend fun projectExists(client: McpClient, id: String): Boolean = runCatching {
        client.call("list_projects", JsonObject(emptyMap()))["result"]?.jsonArray?.any { it.jsonObject["id"].str() == id } == true
    }.getOrDefault(false)

    /** Imported media: Clapchat asset id to OpenChatCut pool id, and what OpenChatCut measured. */
    private data class OccAssets(val ids: Map<String, String>, val pool: Pool) {
        fun id(assetId: String) = ids.getValue(assetId)
        /** Null too for an asset the project lists but the timeline does not play (what a fixed file was made from): it is not imported. */
        fun frames(assetId: String) = ids[assetId]?.let { pool.frames[it] }
    }

    /** The project's media pool: pool id to file name and length in frames, at the timeline's fps. */
    private data class Pool(val names: Map<String, String>, val frames: Map<String, Int>, val fps: Int?)

    private suspend fun readPool(client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject): Pool {
        // An answer over 16,000 characters is withheld, and a pool grows with every export: read it by the start of its ids then.
        suspend fun read(ids: String): List<JsonObject> {
            val r = client.call("read_project", args { put("view", "assets"); if (ids.isNotEmpty()) put("assetId", ids) })
            return when {
                r["mediaPool"] != null -> listOf(r)
                ids.length < 3 -> "0123456789abcdef".flatMap { read(ids + it) }
                else -> throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not list its media: ${r.toString().take(200)}")
            }
        }
        val parts = read("")
        val r = parts.first()
        val listed = parts.flatMap { p -> p["mediaPool"]?.jsonObject?.get("assets")?.jsonArray?.map { it.jsonObject }.orEmpty() }
        val count = r["mediaPool"]?.jsonObject?.get("assetCount")?.jsonPrimitive?.intOrNull
        if (count != null && count != listed.size) throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut listed ${listed.size} of its $count media.")
        val assets = listed
            .filter { it["offline"]?.jsonPrimitive?.contentOrNull != "true" }
        val fps = r["timelines"]?.jsonArray?.map { it.jsonObject }?.let { t -> t.firstOrNull { it["active"]?.jsonPrimitive?.contentOrNull == "true" } ?: t.firstOrNull() }
            ?.get("fps")?.jsonPrimitive?.intOrNull
        return Pool(
            names = assets.mapNotNull { a -> a["id"].str()?.let { id -> a["name"].str()?.let { id to it } } }.toMap(),
            frames = assets.mapNotNull { a -> a["id"].str()?.let { id -> a["durationInFrames"]?.jsonPrimitive?.intOrNull?.let { id to it } } }.toMap(),
            fps = fps,
        )
    }

    /**
     * Makes sure every medium of the render is in the project's pool. Remembered ids are checked
     * against the pool first: a failed export discards its edit session, and with it the media it
     * imported, so an id saved during that session points at nothing.
     */
    private suspend fun importAssets(
        client: McpClient,
        args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        projectId: String,
        link: OccLink,
        request: RenderRequest,
    ): OccAssets {
        val media = requireNotNull(config.mediaDir)
        var pool = readPool(client, args)
        val known = link.assets.filterValues { it in pool.names }.toMutableMap()
        if (known.size < link.assets.size) log.info("Re-importing {} medium(s) OpenChatCut no longer has", link.assets.size - known.size)
        val needed = request.assets.values.filter { it.asset.id !in known }
        if (needed.isNotEmpty()) {
            val result = client.call("import_assets", args {
                put("paths", buildJsonArray { needed.forEach { add(JsonPrimitive("$media/${it.asset.id}.${it.ext}")) } })
            })
            result["imported"]?.jsonArray?.forEach { e ->
                val name = e.jsonObject["name"].str() ?: return@forEach
                known[name.substringBeforeLast('.')] = e.jsonObject["id"].str() ?: return@forEach
            }
            pool = readPool(client, args)
            // Media already in the pool comes back as a skipped duplicate: find it by file name.
            pool.names.forEach { (id, name) -> if (needed.any { it.asset.id == name.substringBeforeLast('.') }) known.putIfAbsent(name.substringBeforeLast('.'), id) }
            // OpenChatCut skips a file whose bytes it already has (the same clip picked twice, say as
            // an overlay too) and names only the first copy: reuse that copy's id.
            needed.filter { it.asset.id !in known }.forEach { m ->
                request.assets.values.firstOrNull { o ->
                    o.asset.id in known && o.asset.id != m.asset.id &&
                        runCatching { java.nio.file.Files.mismatch(m.original, o.original) == -1L }.getOrDefault(false)
                }?.let { same -> known[m.asset.id] = known.getValue(same.asset.id) }
            }
            val missing = needed.filter { it.asset.id !in known }
            if (missing.isNotEmpty()) throw BackendException(ErrorCodes.BACKEND_FAILED,
                "OpenChatCut could not import ${missing.joinToString { it.asset.name }}. Check that OPENCHATCUT_MEDIA_DIR points at the shared media folder.")
        }
        if (known != link.assets) saveLink(projectId, link.copy(assets = known))
        return OccAssets(known, pool)
    }

    /**
     * Video tracks bottom to top: the main one, the ones above it that crossfades need, one per overlay layer, the flashes (white over the whole video), the
     * text layers (each draws its own box), then the stickers on top.
     */
    private data class Tracks(val video: List<String>, val overlays: List<String>, val flash: List<String>, val text: List<String>, val stickers: List<String>, val audio: List<String>)

    private suspend fun ensureTracks(
        client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        crossfadeLayers: Int, overlayLayers: Int, flashLayers: Int, textLayers: Int, stickerLayers: Int, audioLayers: Int,
    ): Tracks {
        suspend fun list() = client.call("edit_track", args { put("action", "list") })["result"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        var tracks = list()
        repeat(max(0, max(1, audioLayers) - tracks.count { it["trackType"].str() == "audio" })) {
            client.call("edit_track", args { put("action", "create"); put("json", """{"trackType":"audio"}""") })
        }
        repeat(max(0, 1 + crossfadeLayers + overlayLayers + flashLayers + textLayers + stickerLayers - tracks.count { it["trackType"].str() == "video" })) {
            client.call("edit_track", args { put("action", "create"); put("json", """{"trackType":"video"}""") })
        }
        tracks = list()
        val videos = tracks.filter { it["trackType"].str() == "video" }.sortedBy { it["order"]?.jsonPrimitive?.intOrNull ?: 0 }.map { it["id"].str()!! }
        val audio = tracks.filter { it["trackType"].str() == "audio" }.sortedBy { it["order"]?.jsonPrimitive?.intOrNull ?: 0 }.map { it["id"].str()!! }
        val overlayBase = 1 + crossfadeLayers
        val flashBase = overlayBase + overlayLayers
        val textBase = flashBase + flashLayers
        val stickerBase = textBase + textLayers
        return Tracks(
            video = videos.subList(0, overlayBase), overlays = videos.subList(overlayBase, flashBase),
            flash = List(flashLayers) { videos[flashBase + it] },
            text = List(textLayers) { videos[textBase + it] },
            stickers = List(stickerLayers) { videos[stickerBase + it] },
            audio = audio,
        )
    }

    /**
     * The music and the sounds that play, in layers where none touch. OpenChatCut moves an item that overlaps
     * another to after it, and a speed change pushes the items that follow it end to end; each item is first
     * placed at normal speed, so it reserves the longer of its two lengths, plus two frames.
     */
    private fun audioLayers(p: Project, gapUs: Long = 2_000_000L / p.fps): List<List<AudioItem>> {
        val layers = mutableListOf<MutableList<AudioItem>>()
        fun end(a: AudioItem) = a.startUs + max(a.durationUs, a.sourceDurationUs) + gapUs
        (listOfNotNull(TimelineOps.music(p)) + TimelineOps.sounds(p)).filter { !it.muted && it.durationUs > 0 }.sortedBy { it.startUs }.forEach { a ->
            val free = layers.firstOrNull { l -> end(l.last()) <= a.startUs }
            if (free != null) free += a else layers += mutableListOf(a)
        }
        return layers
    }

    /**
     * Text items in layers where none overlap: OpenChatCut moves an item that overlaps another on the
     * same track to after it, so a caption under a title would push the title later.
     */
    private fun textLayers(p: Project): List<List<TextItem>> {
        val layers = mutableListOf<MutableList<TextItem>>()
        TimelineOps.allTexts(p).sortedBy { it.startUs }.forEach { t ->
            val free = layers.firstOrNull { l -> l.last().let { it.startUs + it.durationUs } <= t.startUs }
            if (free != null) free += t else layers += mutableListOf(t)
        }
        return layers.ifEmpty { listOf(mutableListOf()) }
    }

    /** Items in layers where none overlap, as OpenChatCut needs on one track. */
    private fun <T> layered(items: List<T>, start: (T) -> Long, length: (T) -> Long): List<List<T>> {
        val layers = mutableListOf<MutableList<T>>()
        items.sortedBy(start).forEach { t ->
            val free = layers.firstOrNull { l -> l.last().let { start(it) + length(it) } <= start(t) }
            if (free != null) free += t else layers += mutableListOf(t)
        }
        return layers
    }

    private fun stickerLayers(p: Project): List<List<StickerItem>> = layered(TimelineOps.stickers(p), { it.startUs }, { it.durationUs })

    private fun flashLayers(p: Project): List<List<VideoFxItem>> =
        layered(TimelineOps.fxItems(p).filter { it.kind == VideoFx.Flash }, { it.startUs }, { it.durationUs })

    private fun overlayLayers(p: Project): List<List<OverlayItem>> =
        p.tracks.filter { t -> t.id != Project.MAIN_TRACK_ID && t.items.any { it is OverlayItem } }.map { t -> t.items.filterIsInstance<OverlayItem>() }

    private suspend fun buildTimeline(
        client: McpClient,
        args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        request: RenderRequest,
        occAssets: OccAssets,
        tracks: Tracks,
        map: OccMapping,
        crossfades: CrossfadePlan?,
        fps: Int,
        warnings: MutableList<String>,
    ) {
        suspend fun edit(key: String, items: List<JsonElement>) = items.chunked(ITEMS_A_CALL).flatMap { some ->
            client.call("edit_item", args { put(key, JsonArray(some)) }).let { reply ->
                reply["results"]?.jsonArray ?: if (key == "updates") emptyList() else
                    throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not say where it placed the clips: ${reply.toString().take(200)}")
            }
        }
        suspend fun addItems(items: List<JsonElement>) = edit("adds", items)
        suspend fun updateItems(items: List<JsonElement>) = edit("updates", items)
        val p = request.project
        if (TimelineOps.clips(p).isEmpty()) throw BackendException(ErrorCodes.EMPTY_TIMELINE, "The timeline is empty: add a clip first.")
        fun frames(us: Long) = map.frames(us)
        fun source(assetId: String) = request.assets.getValue(assetId).asset.let { OccMapping.Source(it.width, it.height) }
        // Where an effect starts or ends inside a clip, the clip goes in as two pieces, so the effect covers only its own.
        val pieces = crossfades?.items?.map { it.piece } ?: VideoFxLook.pieces(p)
        val clips = pieces.map { it.clip }
        crossfades?.lost?.takeIf { it > 0 }?.let {
            warnings += "$it crossfade(s) became a cut: neither clip has any footage left beyond the cut. Trim one of them a little to make room."
        }

        // Clips are appended one after another; speed then retimes them and OpenChatCut ripples the rest.
        val adds = buildJsonArray {
            clips.forEachIndexed { i, c ->
                val a = request.assets.getValue(c.assetId).asset
                val length = crossfades?.items?.get(i)?.frames
                add(buildJsonObject {
                    put("type", if (a.kind == MediaKind.Image) "image" else "video")
                    put("assetId", occAssets.id(c.assetId))
                    put("track", tracks.video[crossfades?.items?.get(i)?.layer ?: 0])
                    if (a.kind == MediaKind.Image) put("durationInFrames", length ?: frames(c.durationUs).coerceAtLeast(1))
                    // Never longer than planned, so that every clip still has its place ahead of it when it is moved there.
                    else if (length != null) frames(c.sourceInUs).let { from ->
                        val to = from + (length * c.speed).toInt().coerceAtLeast(1)
                        sourceWindow(this, from * 1_000_000L / fps, to * 1_000_000L / fps, occAssets.frames(c.assetId), occAssets.pool.fps ?: fps)
                    }
                    else sourceWindow(this, c.sourceInUs, c.sourceOutUs, occAssets.frames(c.assetId), occAssets.pool.fps ?: fps)
                })
            }
        }
        val placed = addItems(adds)
            .map { it.jsonObject["placed"]?.jsonObject?.get("itemId").str() ?: throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not place a clip") }
        val itemOf = clips.map { it.id }.zip(placed).toMap()

        // In a call of its own: OpenChatCut stretches the keyframes an item already has when its speed changes, and ours
        // are at the times of the finished clip.
        val speeds = buildJsonArray {
            clips.filter { it.speed != 1.0 && request.assets.getValue(it.assetId).asset.kind == MediaKind.Video }.forEach { c ->
                add(buildJsonObject { put("type", "video"); put("itemId", itemOf.getValue(c.id)); put("speed", c.speed) })
            }
        }
        if (speeds.isNotEmpty()) updateItems(speeds)

        val looks = mutableListOf<Pair<String, String>>()
        val updates = buildJsonArray {
            // Last first: appended end to end, every clip of a crossfade moves right, into room its follower has left.
            (if (crossfades != null) pieces.indices.reversed() else pieces.indices).forEach { i ->
                val piece = pieces[i]; val item = crossfades?.items?.get(i)
                val c = piece.clip
                val a = request.assets.getValue(c.assetId).asset
                val isVideo = a.kind == MediaKind.Video
                val volume = if (c.muted || !a.hasAudio) 0.0 else c.volume
                add(buildJsonObject {
                    put("type", if (isVideo) "video" else "image"); put("itemId", itemOf.getValue(c.id))
                    if (item != null) { put("fromFrame", item.startFrame); put("durationInFrames", item.frames) }
                    if (isVideo && volume != 1.0) put("volume", volume)
                    if (item?.backdrop == true) {
                        map.backdrop(this, source(c.assetId), c.blurFill, c.keyframes, c.effects)
                        return@buildJsonObject
                    }
                    // On a blurred canvas the whole clip shows, as in the preview.
                    map.visual(this, c.transform, c.crop, VideoFxLook.pieceKeyframes(piece), source(c.assetId), c.durationUs, volume.takeIf { isVideo }, c.effects, contain = c.blurFill > 0)
                    map.colour(this, c.effects).forEach { looks += itemOf.getValue(c.id) to it }
                    if (c.blurFill > 0 && (item?.layer ?: 0) == 0) { put("backgroundFill", true); put("backgroundFillStrength", c.blurFill) }
                })
            }
        }
        updateItems(updates)

        // Overlays: one OpenChatCut track per layer, placed in time, then positioned.
        val layers = overlayLayers(p)
        if (layers.isNotEmpty()) {
            val all = layers.withIndex().flatMap { (i, items) -> items.map { it to tracks.overlays[i] } }
            val overlayAdds = buildJsonArray {
                all.forEach { (o, track) ->
                    val a = request.assets.getValue(o.assetId).asset
                    add(buildJsonObject {
                        put("type", if (a.kind == MediaKind.Image) "image" else "video")
                        put("assetId", occAssets.id(o.assetId)); put("track", track); put("fromFrame", frames(o.startUs))
                        if (a.kind == MediaKind.Image) put("durationInFrames", frames(o.durationUs).coerceAtLeast(1))
                        else sourceWindow(this, o.sourceInUs, o.sourceOutUs, occAssets.frames(o.assetId), occAssets.pool.fps ?: fps)
                    })
                }
            }
            val ids = addItems(overlayAdds)
                .map { it.jsonObject["placed"]?.jsonObject?.get("itemId").str() ?: throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut did not place an overlay") }
            val overlayUpdates = buildJsonArray {
                all.zip(ids).forEach { (pair, id) ->
                    val o = pair.first
                    val a = request.assets.getValue(o.assetId).asset
                    val isVideo = a.kind == MediaKind.Video
                    val volume = if (o.muted || !a.hasAudio) 0.0 else o.volume
                    add(buildJsonObject {
                        put("type", if (isVideo) "video" else "image"); put("itemId", id)
                        if (isVideo && volume != 1.0) put("volume", volume)
                        map.visual(this, o.transform, o.crop, o.keyframes, source(o.assetId), o.durationUs, volume.takeIf { isVideo }, o.effects, contain = true)
                        map.colour(this, o.effects).forEach { looks += id to it }
                    })
                }
            }
            updateItems(overlayUpdates)
        }

        // The effects' shaders, after the colour of each piece, in the order the effects were added.
        val shaders = buildJsonArray {
            pieces.forEach { piece ->
                piece.fx.flatMap { VideoFxLook.passes(it.kind, it.intensity) }.forEach { pass ->
                    add(buildJsonObject {
                        put("type", "effect"); put("targetItemId", itemOf.getValue(piece.clip.id)); put("assetId", OccMapping.shaderAsset(pass.shader))
                        putJsonObject("propertyOverrides") { OccMapping.shaderOverrides(this, pass) }
                    })
                }
            }
        }

        if (looks.isNotEmpty()) {
            runCatching {
                addItems(buildJsonArray {
                    looks.forEach { (item, asset) -> add(buildJsonObject { put("type", "effect"); put("targetItemId", item); put("assetId", asset) }) }
                })
            }.onFailure { warnings += "Some filter looks could not be applied (${it.message}); colours are still adjusted." }
        }
        if (shaders.isNotEmpty()) addItems(shaders)

        val texts = TimelineOps.allTexts(p)
        val layerOf = textLayers(p).flatMapIndexed { i, l -> l.map { it.id to i } }.toMap()
        val sounds = audioLayers(p).withIndex().flatMap { (i, l) -> l.map { it to tracks.audio[i] } }
        val flashes = flashLayers(p).withIndex().flatMap { (i, l) -> l.map { it to tracks.flash[i] } }
        val stickers = stickerLayers(p).withIndex().flatMap { (i, l) -> l.map { it to tracks.stickers[i] } }
        // A sound taken out of a clip, or a mono one, plays from the stereo audio copy the export made of it.
        fun audioAsset(a: AudioItem) = RenderRequest.audioKey(a.assetId).takeIf { it in request.assets } ?: a.assetId
        val overlays = buildJsonArray {
            clips.filterIndexed { i, _ -> crossfades?.items?.get(i)?.backdrop != true }.zipWithNext().forEach { (out, inc) -> transitionAdd(out, itemOf.getValue(out.id), itemOf.getValue(inc.id), ::frames)?.let { add(it) } }
            texts.forEach { t ->
                add(buildJsonObject {
                    put("type", "text"); put("text", if (t.style.uppercase) t.text.uppercase() else t.text); put("track", tracks.text[layerOf.getValue(t.id)])
                    put("fromFrame", frames(t.startUs)); put("durationInFrames", frames(t.durationUs).coerceAtLeast(1))
                    put("fontSize", map.fontSize(t.style, t.transform.scale))
                    put("color", t.style.color); put("fontWeight", if (t.style.bold) 700 else 400)
                    put("align", t.style.align.name.lowercase())
                })
            }
            flashes.forEach { (f, track) ->
                add(buildJsonObject {
                    put("type", "solid"); put("color", "#FFFFFF"); put("track", track)
                    put("fromFrame", frames(f.startUs)); put("durationInFrames", frames(f.durationUs).coerceAtLeast(1))
                })
            }
            stickers.forEach { (st, track) ->
                add(buildJsonObject {
                    put("type", "image"); put("assetId", occAssets.id(st.assetId)); put("track", track)
                    put("fromFrame", frames(st.startUs)); put("durationInFrames", frames(st.durationUs).coerceAtLeast(1))
                })
            }
            sounds.forEach { (a, track) ->
                val asset = audioAsset(a)
                add(buildJsonObject {
                    put("type", "audio"); put("assetId", occAssets.id(asset)); put("track", track)
                    put("fromFrame", frames(a.startUs))
                    sourceWindow(this, a.sourceInUs, a.sourceOutUs, occAssets.frames(asset), occAssets.pool.fps ?: fps)
                })
            }
        }
        if (overlays.isNotEmpty()) {
            val results = addItems(overlays)
            val placedTexts = results.filter { it.jsonObject["kind"].str() == "text" }.map { it.jsonObject["placed"]!!.jsonObject["itemId"].str()!! }
            val placedAudio = results.filter { it.jsonObject["kind"].str() == "audio" }.map { it.jsonObject["placed"]!!.jsonObject["itemId"].str()!! }
            val placedSolids = results.filter { it.jsonObject["kind"].str() == "solid" }.map { it.jsonObject["placed"]!!.jsonObject["itemId"].str()!! }
            val placedStickers = results.filter { it.jsonObject["kind"].str() == "image" }.map { it.jsonObject["placed"]!!.jsonObject["itemId"].str()!! }
            val follow = buildJsonArray {
                texts.zip(placedTexts).forEach { (t, id) ->
                    add(buildJsonObject {
                        put("type", "text"); put("itemId", id)
                        putJsonObject("props") { map.textProps(this, t.style, t.transform.scale) }
                        // OpenChatCut offsets from the centre in percent of the canvas.
                        putJsonObject("transform") {
                            put("x", (t.transform.x - 0.5) * 100); put("y", (t.transform.y - 0.5) * 100)
                            if (t.transform.rotation != 0.0) put("rotation", t.transform.rotation)
                            if (t.transform.opacity != 1.0) put("opacity", t.transform.opacity)
                        }
                        map.textKeyframes(this, t.transform, t.keyframes)
                        t.effects.filterIsInstance<FadeEffect>().firstOrNull()?.let { f ->
                            if (f.inUs > 0) put("fadeInSeconds", f.inUs / 1e6); if (f.outUs > 0) put("fadeOutSeconds", f.outUs / 1e6)
                        }
                    })
                }
                flashes.map { it.first }.zip(placedSolids).forEach { (f, id) ->
                    add(buildJsonObject {
                        put("type", "solid"); put("itemId", id)
                        putJsonObject("keyframes") { map.opacityKeys(this, VideoFxLook.flashKeys(f)) }
                    })
                }
                stickers.map { it.first }.zip(placedStickers).forEach { (st, id) ->
                    add(buildJsonObject {
                        put("type", "image"); put("itemId", id)
                        map.visual(this, st.transform, null, StickerMotions.keyframes(st), source(st.assetId), st.durationUs, null, st.effects, contain = true)
                    })
                }
                sounds.map { it.first }.zip(placedAudio).forEach { (a, id) ->
                    audioUpdate(a, id, SoundMix.duckCurve(p, a).map { (at, v) -> frames(at) to v })?.let { add(it) }
                }
            }
            if (follow.isNotEmpty()) updateItems(follow)
        }

        var end = 0L
        val expected = clips.mapIndexed { i, c ->
            val item = crossfades?.items?.get(i)
            val start = end
            end += c.durationUs
            Triple(itemOf.getValue(c.id), item?.startFrame ?: frames(start), item?.frames ?: frames(c.durationUs))
        }
        verifyLayout(client, args, expected, warnings)
    }

    /**
     * Speed, volume and fades of a placed sound, or null when it plays as imported. [duck] is its level over its own
     * frames when it steps down under voices ([SoundMix.duckCurve]); OpenChatCut's volume keyframes replace the
     * plain volume and multiply with the fades, as [SoundMix.gainAt] does in the preview.
     */
    internal fun audioUpdate(a: AudioItem, itemId: String, duck: List<Pair<Int, Double>> = emptyList()): JsonObject? {
        val fade = a.effects.filterIsInstance<AudioFadeEffect>().firstOrNull()?.takeIf { it.inUs > 0 || it.outUs > 0 }
        if (a.volume == 1.0 && a.speed == 1.0 && fade == null && duck.isEmpty()) return null
        return buildJsonObject {
            put("type", "audio"); put("itemId", itemId)
            if (a.speed != 1.0) put("speed", a.speed)
            if (a.volume != 1.0) put("volume", a.volume)
            fade?.let { if (it.inUs > 0) put("fadeInSeconds", it.inUs / 1e6); if (it.outUs > 0) put("fadeOutSeconds", it.outUs / 1e6) }
            if (duck.isNotEmpty()) putJsonObject("keyframes") {
                put("volume", buildJsonArray {
                    duck.forEach { (f, v) -> add(buildJsonObject { put("frame", f); put("value", (v * 1000).roundToLong() / 1000.0); put("easing", "linear") }) }
                })
            }
        }
    }

    private fun sourceWindow(out: JsonObjectBuilder, inUs: Long, outUs: Long, assetFrames: Int?, fps: Int) {
        val (start, end) = sourceWindowSeconds(inUs, outUs, assetFrames, fps)
        out.put("sourceStartSeconds", start); out.put("sourceEndSeconds", end)
    }

    private fun transitionAdd(out: Clip, outId: String, inId: String, frames: (Long) -> Int): JsonObject? {
        val t = out.transitionOut ?: return null
        val asset = TRANSITIONS[t.kind] ?: return null
        return buildJsonObject {
            put("type", "transition"); put("assetId", asset)
            put("outgoingItemId", outId); put("incomingItemId", inId)
            put("durationInFrames", frames(t.durationUs).coerceAtLeast(1))
        }
    }

    /** Checks that OpenChatCut laid the clips out as the app expects; a mismatch becomes a warning. */
    private suspend fun verifyLayout(
        client: McpClient,
        args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        expected: List<Triple<String, Int, Int>>,
        warnings: MutableList<String>,
    ) {
        val items = (client.call("read_timeline", args { })["items"]?.jsonArray
            // Withheld when long, like every answer over 16,000 characters.
            ?: expected.chunked(10).flatMap { some ->
                client.call("read_project", args { put("view", "timeline"); put("itemId", some.joinToString(",") { it.first }) })["timeline"]?.jsonObject?.get("items")?.jsonArray.orEmpty()
            }).associateBy { it.jsonObject["id"].str() }
        if (expected.any { it.first !in items }) log.warn("The layout was checked for {} of {} clips", expected.count { it.first in items }, expected.size)
        for ((id, from, frames) in expected) {
            val item = items[id]?.jsonObject ?: continue
            val start = item["startFrame"]?.jsonPrimitive?.intOrNull ?: continue
            val len = item["durationInFrames"]?.jsonPrimitive?.intOrNull ?: continue
            if (kotlin.math.abs(start - from) > 1 || kotlin.math.abs(len - frames) > 1) {
                warnings += "OpenChatCut placed a clip at frame $start (expected $from); timing may differ slightly."
                log.warn("Layout mismatch for item {}: start {} len {} expected {} {}", id, start, len, from, frames)
                return
            }
        }
    }

    /**
     * `export_video` scales to 1080p at most, but renders the open timeline at its own size whatever that is: for the
     * render that timeline becomes a 4K one with a copy of itself nested in it. Everything is enlarged together
     * (letters as outlines, clips from their full resolution), so the video is the 1080p one with more pixels; a timeline
     * built at 4K would change whatever OpenChatCut measures in pixels, like the margins text wraps at. The open
     * timeline stays the same one throughout, as versions after v0.2.18 let nobody but the person at the editor change
     * it. Once the video is safe, [shrink] and a new build put it back.
     */
    private suspend fun enlarge(client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject, request: RenderRequest) {
        val list = timelines(client, args, "list")
        val main = list["result"]?.jsonArray?.map { it.jsonObject }?.firstOrNull { it["active"]?.jsonPrimitive?.booleanOrNull == true }?.get("id").str()
            ?: throw timelineError("list", list)
        val copied = timelines(client, args, "duplicate") { put("timelineId", main); put("name", COPY_NAME); put("activate", false) }
        val copy = (copied["duplicated"] as? JsonObject)?.get("id").str() ?: throw timelineError("duplicate", copied)
        client.call("clear_timeline", args { })
        resize(client, args, request, Limits.MAX_EXPORT_SHORT_SIDE)
        timelines(client, args, "insert") { put("timelineId", copy); put("startFrame", 0) }
    }

    private suspend fun shrink(client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject, request: RenderRequest) {
        client.call("clear_timeline", args { })
        resize(client, args, request, 1080)
        timelines(client, args, "list")["result"]?.jsonArray?.map { it.jsonObject }?.filter { it["name"].str() == COPY_NAME }?.forEach { copy ->
            timelines(client, args, "delete") { put("timelineId", copy["id"].str()) }
        }
    }

    private suspend fun resize(client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject, request: RenderRequest, shortSide: Int) {
        val (w, h) = request.project.format.size(shortSide)
        timelines(client, args, "update") { put("width", w); put("height", h); put("fit", "contain") }
    }

    private suspend fun timelines(
        client: McpClient, args: (JsonObjectBuilder.() -> Unit) -> JsonObject, action: String, more: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = client.call("manage_timelines", args { put("action", action); more() }).also {
        if (action != "list" && it["ok"]?.jsonPrimitive?.booleanOrNull != true) throw timelineError(action, it)
    }

    private fun timelineError(action: String, r: JsonObject) =
        BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut refused to $action a timeline: ${r["error"].str() ?: r}")

    private suspend fun export(
        client: McpClient,
        args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        request: RenderRequest,
        progress: suspend (RenderProgress) -> Unit,
    ): String {
        val resolution = when {
            // The size of the timeline, see [enlarge].
            request.is4K -> null
            request.shortSide >= 1080 -> "1080p"
            request.shortSide >= 720 -> "720p"
            else -> "480p"
        }
        var renderId: String? = null
        try {
            return pollExport(client, args, request, progress, resolution) { renderId = it }
        } catch (e: CancellationException) {
            renderId?.let { withContext(NonCancellable) { cancelRender(it) } }
            throw e
        } catch (e: StalledRender) {
            renderId?.let { cancelRender(it) }
            throw BackendException(ErrorCodes.BACKEND_FAILED,
                "OpenChatCut's render stopped moving for ${Advance.minutes(config.stallSeconds * 1000)}, so it was stopped. Export again; if it happens again, restart OpenChatCut.")
        }
    }

    /**
     * Stops a render inside OpenChatCut. Its MCP `export_video` has no cancel, but the export job route
     * that `export_video` shares with the editor does (`DELETE /export/job/{id}`, v0.2.18). Writes outside
     * MCP pass its local-device gate only as a same-origin request on its loopback host, as the editor
     * page sends them: without Origin and Sec-Fetch-Site the cancel is refused with 403.
     */
    private suspend fun cancelRender(renderId: String) {
        val host = config.hostHeader ?: io.ktor.http.Url(config.url).let { "${it.host}:${it.port}" }
        val r = runCatching {
            withTimeoutOrNull(CANCEL_TIMEOUT_MS) {
                http.delete(config.url + "/export/job/" + renderId) {
                    config.hostHeader?.let { header(HttpHeaders.Host, it) }
                    header(HttpHeaders.Origin, "http://$host")
                    header("Sec-Fetch-Site", "same-origin")
                }.status
            }
        }
        r.onSuccess { log.info("OpenChatCut render {} cancelled: {}", renderId, it?.value ?: "timed out") }
            .onFailure { log.warn("OpenChatCut render {} could not be cancelled: {}", renderId, it.message) }
    }

    private class StalledRender : Exception()

    private suspend fun pollExport(
        client: McpClient,
        args: (JsonObjectBuilder.() -> Unit) -> JsonObject,
        request: RenderRequest,
        progress: suspend (RenderProgress) -> Unit,
        resolution: String?,
        started: (String) -> Unit,
    ): String {
        var renderId: String? = null
        val advance = Advance(config.stallSeconds * 1000)
        while (true) {
            val r = client.call("export_video", args {
                if (renderId == null) {
                    resolution?.let { put("resolution", it) }; put("fps", request.fps); put("codec", "h264")
                    request.videoBitrate?.let { put("videoBitrate", it.coerceIn(1_000_000, 80_000_000)) }
                    put("name", "clapchat-${request.project.id}")
                } else put("renderId", renderId!!)
                put("timeoutSeconds", 2)
            })
            renderId = r["renderId"].str() ?: renderId
            renderId?.let(started)
            // A stale or rejected answer carries no status: without this the loop would wait for the render to be called stuck.
            r["outcome"].str()?.takeIf { it == "stale" || it == "rejected" }?.let {
                throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut stopped the render ($it): ${r["message"].str() ?: r}")
            }
            when (r["status"].str()) {
                "completed" -> return r["path"].str() ?: throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut finished without a file")
                "failed", "cancelled" -> throw BackendException(ErrorCodes.BACKEND_FAILED, "OpenChatCut render failed: ${r["error"] ?: r["message"] ?: r}")
            }
            val pct = r["progress"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val done = r["processedFrames"]?.jsonPrimitive?.intOrNull
            val total = r["totalFrames"]?.jsonPrimitive?.intOrNull
            val msg = if (done != null && total != null) "Rendering frame $done of $total" else "Rendering"
            progress(RenderProgress(0.18 + 0.74 * (pct / 100.0).coerceIn(0.0, 1.0), msg))
            advance.report("render", "$renderId ${r["status"]} $pct $done")
            if (advance.stalled()) throw StalledRender()
            if (renderId == null) delay(1000)
        }
    }

    private suspend fun download(path: String, output: Path) {
        val tmp = output.resolveSibling(output.fileName.toString() + ".part")
        http.prepareGet(config.url + path) {
            // As long as bytes arrive: a long 4K video is gigabytes.
            timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; socketTimeoutMillis = config.stallSeconds * 1000 }
            config.hostHeader?.let { header(HttpHeaders.Host, it) }
        }.execute { resp ->
            if (!resp.status.isSuccess()) throw BackendException(ErrorCodes.BACKEND_FAILED, "Could not download the render (HTTP ${resp.status.value})")
            tmp.outputStream().use { out -> resp.bodyAsChannel().copyTo(out) }
        }
        Files.move(tmp, output, StandardCopyOption.REPLACE_EXISTING)
    }

    private val RenderRequest.is4K get() = shortSide >= Limits.MAX_EXPORT_SHORT_SIDE

    private fun linkFile(projectId: String): Path = stateDir.resolve("openchatcut-$projectId.json")
    private fun loadLink(projectId: String): OccLink? = linkFile(projectId).takeIf { it.exists() }?.let { json.decodeFromString(OccLink.serializer(), it.readText()) }
    private fun saveLink(projectId: String, link: OccLink) = linkFile(projectId).writeText(json.encodeToString(OccLink.serializer(), link))

    companion object {
        /** OpenChatCut itself waits up to a few seconds for an aborted render to settle. */
        const val CANCEL_TIMEOUT_MS = 15_000L

        /** OpenChatCut withholds an answer over 16,000 characters, and with it the ids of what it placed. */
        const val ITEMS_A_CALL = 25

        /** The nested copy a 4K render makes, see [enlarge]. */
        private const val COPY_NAME = "Clapchat 4K"

        /**
         * The source window in seconds, kept inside the length OpenChatCut measured ([assetFrames] at
         * [fps]): it refuses an end past its last frame, and its count can be a frame shorter than ours.
         */
        fun sourceWindowSeconds(inUs: Long, outUs: Long, assetFrames: Int?, fps: Int): Pair<Double, Double> {
            val start = inUs / 1e6; val end = outUs / 1e6
            if (assetFrames == null || assetFrames <= 0 || fps <= 0) return start to end
            val last = assetFrames.toDouble() / fps
            if (end <= last) return start to end
            return min(start, last - 1.0 / fps).coerceAtLeast(0.0) to last
        }

        const val TESTED_VERSION = "OpenChatCut v0.2.18 and its main branch at bc6aaaf4"
        val REQUIRED_TOOLS = setOf(
            "create_project", "target_project", "begin_edit_session", "review_edit_session", "discard_edit_session",
            "import_assets", "clear_timeline", "set_aspect_ratio", "edit_track", "edit_item", "read_timeline", "export_video",
        )
        /**
         * Our transition kinds mapped to OpenChatCut library transitions. A crossfade is not one: see [CrossfadePlan].
         * These two still draw both clips fitted to the canvas, without their crop, zoom and keyframes.
         */
        val TRANSITIONS = mapOf(
            TransitionKind.Slide to "builtin:tr-whip-pan",
            TransitionKind.Zoom to "builtin:tr-anticipation-zoom",
        )
        private val LEASE_HINTS = listOf("lease", "browser", "owned by", "owner", "takeover")
    }
}
