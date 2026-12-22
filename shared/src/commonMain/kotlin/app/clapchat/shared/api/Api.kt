package app.clapchat.shared.api

import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.CaptionPreset
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.Project
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** HTTP API v1 between the app and the companion server. Paths live here so both sides agree. */
object ApiPaths {
    const val VERSION = 1
    const val BASE = "/api/v1"
    const val INFO = "$BASE/info"
    const val PROJECTS = "$BASE/projects"
    const val UPLOADS = "$BASE/uploads"
    const val ASSETS = "$BASE/assets"
    /** POST [LinkOriginal]: an asset from a file already on the server's disks, used where it is. */
    const val LINK = "$ASSETS/link"
    /** GET, with an optional `path`: the videos in the server folders [LINK] takes files from ([OriginalsList]). */
    const val ORIGINALS = "$BASE/originals"
    /** GET with a `path`: a small picture of that video. */
    const val ORIGINAL_THUMBNAIL = "$ORIGINALS/thumbnail"
    const val EXPORTS = "$BASE/exports"
    /** GET: the built-in music and sound effects, [LibraryItem]s. */
    const val LIBRARY = "$BASE/library"
    /** GET: the built-in stickers, [StickerInfo]s. */
    const val STICKERS = "$BASE/stickers"
    const val MCP = "/mcp"

    fun project(id: String) = "$PROJECTS/$id"
    fun projectExports(id: String) = "$PROJECTS/$id/exports"
    fun upload(id: String) = "$UPLOADS/$id"
    fun asset(id: String) = "$ASSETS/$id"
    fun assetProxy(id: String) = "$ASSETS/$id/proxy"
    /** What a see-through video plays from over others in the preview: twice as tall, its colour (times its opacity) above its opacity. */
    fun assetLayer(id: String) = "$ASSETS/$id/$LAYER"
    const val LAYER = "layer"
    fun assetThumbnail(id: String) = "$ASSETS/$id/thumbnail"
    fun assetFilmstrip(id: String) = "$ASSETS/$id/filmstrip"
    /** The loudness of a file's sound, [Waveform.PER_SECOND] bytes a second (0 silent, 255 full scale); 404 when it has none. */
    fun assetWaveform(id: String) = "$ASSETS/$id/waveform"
    const val TOOLS = "$BASE/tools"
    fun projectTools(id: String) = "$PROJECTS/$id/tools"
    /** POST a [ToolRequest]: what it would take ([ToolEstimate]), without starting it. */
    fun projectToolEstimate(id: String) = "$PROJECTS/$id/tools/estimate"
    fun tool(id: String) = "$TOOLS/$id"
    fun export(id: String) = "$EXPORTS/$id"
    /** GET: a library sound itself, to listen to before adding it. */
    fun libraryAudio(id: String) = "$LIBRARY/$id/audio"
    /** POST: makes a library sound an asset (once; later calls return the same one) and returns its [Asset]. */
    fun libraryAsset(id: String) = "$LIBRARY/$id/asset"
    /** GET: a built-in sticker's picture (PNG with transparency); `?size=small` for the picker. */
    fun stickerImage(id: String, small: Boolean = false) = "$STICKERS/$id/image" + if (small) "?size=small" else ""
    /** POST: makes a built-in sticker an asset (once; later calls return the same one) and returns its [Asset]. */
    fun stickerAsset(id: String) = "$STICKERS/$id/asset"
    fun exportFile(id: String) = "$EXPORTS/$id/file"
    /** GET: the project's chat and agent status. */
    fun projectAgent(id: String) = "$PROJECTS/$id/agent"
    /** POST [AgentMessage]: starts a turn; the reply streams [AgentEvent]s. */
    fun agentMessages(id: String) = "$PROJECTS/$id/agent/messages"
    /** POST recorded speech (body = the audio file): transcribed, then the same turn as a typed message. */
    fun agentVoice(id: String) = "$PROJECTS/$id/agent/voice"
    /** POST: stops the turn in progress. */
    fun agentStop(id: String) = "$PROJECTS/$id/agent/stop"
    /** GET `?since=<revision>`: [ChangesReply]. */
    fun projectChanges(id: String) = "$PROJECTS/$id/changes"

    /** Header carrying the byte offset of an upload chunk (and the server's offset in replies). */
    const val UPLOAD_OFFSET = "Upload-Offset"
    /** Header carrying the project revision a write is based on. */
    const val BASE_REVISION = "Base-Revision"
    /**
     * Header of a project PUT whose base is no longer the latest revision: [REJECT] asks for [ErrorCodes.CONFLICT]
     * (the app merges on its side, where it can show and undo what came in); without it the server merges.
     */
    const val ON_CONFLICT = "On-Conflict"
    const val REJECT = "reject"
    /** Header the in-app agent sends on its MCP calls, so its writes are tagged with the chat turn. */
    const val TURN = "Clapchat-Turn"
    /** MCP Streamable HTTP session header, handed out on `initialize`. */
    const val MCP_SESSION = "Mcp-Session-Id"
}

@Serializable
data class ServerInfo(
    val name: String,
    val version: String,
    val apiVersion: Int,
    val backend: BackendStatus,
    /** Short side of the proxies the server makes, in pixels. */
    val proxyShortSide: Int,
    val mcpPath: String = ApiPaths.MCP,
    /** Every address this server can be reached at, so a phone learns new ones without pairing again. */
    val addresses: List<String> = emptyList(),
    /** Server tools this server can run now; a tool missing here is hidden in the app. */
    val tools: List<ToolKind> = emptyList(),
    /** True when Stabilize can also hold a picked subject still ([app.clapchat.shared.model.StabilizeLevel.Subject]). */
    val holdsSubject: Boolean = false,
    /** True when Remove background can also keep what stands still ([app.clapchat.shared.model.Keep.Still]). */
    val keepsStill: Boolean = false,
    /** True when the app can browse and add videos from the server's own disks ([ApiPaths.ORIGINALS]). */
    val originals: Boolean = false,
    /** Largest output short side this server supports, in pixels. Older servers export up to 1080p. */
    val maxExportShortSide: Int = ExportRequest.DEFAULT_SHORT_SIDE,
)

@Serializable
data class BackendStatus(
    val kind: String,
    val ready: Boolean,
    /** Plain-words state for the user, e.g. "OpenChatCut v0.2.18 reachable". */
    val detail: String,
)

@Serializable
data class ProjectSummary(
    val id: String,
    val name: String,
    val updatedAt: Long,
    val revision: Long,
    val durationUs: Long,
    val clipCount: Int,
    val format: String,
    /** First clip's asset, for a cover image. */
    val coverAssetId: String? = null,
)

@Serializable
enum class AssetState { @SerialName("uploading") Uploading, @SerialName("processing") Processing, @SerialName("ready") Ready, @SerialName("failed") Failed }

@Serializable
data class Asset(
    val id: String,
    val name: String,
    val kind: MediaKind,
    val size: Long,
    val state: AssetState,
    val durationUs: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false,
    val error: String? = null,
    /** Goes up when the server makes the preview file again: the address the app keeps it under changes with it. */
    val proxyVersion: Int = 0,
    /** A video with transparency, which has a preview for lying over others ([ApiPaths.assetLayer]). */
    val alpha: Boolean = false,
)

/** A piece of the built-in library: free to use (CC0), with where it came from. */
@Serializable
data class LibraryItem(
    val id: String,
    val title: String,
    val kind: LibraryKind,
    /** A mood for music (Upbeat, Chill…), a family for effects (Whoosh, Pop…). */
    val category: String,
    val durationUs: Long,
    val author: String,
    val license: String,
    val source: String,
)

@Serializable
enum class LibraryKind { @SerialName("music") Music, @SerialName("effect") Effect }

@Serializable
data class LibraryList(val items: List<LibraryItem>)

/** A built-in sticker: drawn for the project (CC0), in a [category] (faces, reactions, arrows, shapes, frames, labels). */
@Serializable
data class StickerInfo(
    val id: String,
    val title: String,
    val category: String,
    /** Words a search finds it by, lower case. */
    val tags: List<String> = emptyList(),
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
data class StickerList(val items: List<StickerInfo>)

@Serializable
data class CreateUpload(
    /** Chosen by the app, so the timeline can use the clip before the upload ends. */
    val assetId: String,
    val name: String,
    val size: Long,
    val mimeType: String,
)

/** Use the file at [path] on the server's own disks as an original, without copying it. */
@Serializable
data class LinkOriginal(
    /** Absolute path, inside one of the folders the server allows. */
    val path: String,
    /** The id the asset gets; null reuses the asset already linked to this file, or makes a new one. */
    val assetId: String? = null,
    /** Name shown in the app; null takes the file's. */
    val name: String? = null,
)

/** A folder of the server; [offline] when it is allowed but not there now, as on a disk that is not connected. */
@Serializable
data class ServerFolder(val path: String, val name: String, val offline: Boolean = false)

/** A video on the server's disks, to be added with [LinkOriginal]. */
@Serializable
data class ServerVideo(
    val path: String,
    val name: String,
    val size: Long,
    /** When it was last written, for a camera's file when it was shot, in the server's own time: `2026-01-31T14:07:24`. */
    val date: String,
    /** Null until the server has read the file, which goes on after the folder is shown. */
    val durationUs: Long? = null,
    val width: Int = 0,
    val height: Int = 0,
    val hasAudio: Boolean = false,
    /** False for a file that turned out not to be a video the server can use. */
    val readable: Boolean = true,
)

@Serializable
data class OriginalsList(
    /** Null for the list of the allowed folders. */
    val folder: ServerFolder? = null,
    /** The folder above; empty for the list of the allowed folders, null when there is nothing above. */
    val parent: String? = null,
    val folders: List<ServerFolder> = emptyList(),
    val videos: List<ServerVideo> = emptyList(),
)

@Serializable
data class UploadStatus(
    val id: String,
    val assetId: String,
    val size: Long,
    val offset: Long,
    val complete: Boolean,
)

@Serializable
data class ExportRequest(
    /** Short side in pixels: 1080 gives 1080x1920 for 9:16. */
    val shortSide: Int = DEFAULT_SHORT_SIDE,
    val fps: Int? = null,
    /** Video bitrate in bits per second; null lets the backend choose. */
    val videoBitrate: Long? = null,
    /** Aim for a file about this big; it sets the bitrate from the length. */
    val targetSizeBytes: Long? = null,
) {
    companion object {
        const val DEFAULT_SHORT_SIDE = 1080
    }
}

/** One-tap export settings. [ExportRequest] holds the details. */
@Serializable
enum class ExportPreset(val label: String, val request: ExportRequest) {
    @SerialName("social") Social("Reels, Shorts, TikTok", ExportRequest(1080, 30, 12_000_000)),
    @SerialName("4k") FourK("4K", ExportRequest(Limits.MAX_EXPORT_SHORT_SIDE, 30, 45_000_000)),
    @SerialName("smooth") Smooth("1080p 60 fps", ExportRequest(1080, 60, 20_000_000)),
    @SerialName("youtube") YouTube("YouTube 1080p", ExportRequest(1080, 30, 16_000_000)),
    @SerialName("small") Small("Small 720p", ExportRequest(720, 30, 4_000_000)),
    @SerialName("whatsapp") Messaging("Under 16 MB", ExportRequest(720, 30, targetSizeBytes = 15_000_000)),
}

@Serializable
enum class ExportState { @SerialName("queued") Queued, @SerialName("preparing") Preparing, @SerialName("rendering") Rendering, @SerialName("finishing") Finishing, @SerialName("done") Done, @SerialName("failed") Failed }

@Serializable
data class ExportJob(
    val id: String,
    val projectId: String,
    val projectRevision: Long,
    val state: ExportState,
    /** 0..1 over the whole job. */
    val progress: Double,
    val etaSeconds: Long? = null,
    /** Plain-words step, e.g. "Rendering 120 of 240 frames". */
    val message: String = "",
    val error: ApiError? = null,
    val sizeBytes: Long? = null,
    val durationUs: Long? = null,
    val fileName: String? = null,
    /** Non-fatal notes, e.g. "The OpenChatCut project could not be updated: open in a browser". */
    val warnings: List<String> = emptyList(),
    val createdAt: Long,
)

/**
 * A server tool run on one clip (or the whole project). The server never edits the project itself:
 * the app applies [ToolResult] as one undoable edit, exactly like a tap.
 */
@Serializable
data class ToolRequest(
    val tool: ToolKind,
    /** The clip to work on (or the overlay, for picture fixes); null for whole-project tools (captions over every clip). */
    val clipId: String? = null,
    /** Several clips in one go, for [ToolKind.Reframe]; empty means [clipId], or every clip when that is null too. */
    val clipIds: List<String> = emptyList(),
    /** Timeline time for freeze frames. */
    val atUs: Long? = null,
    /** Slow-motion factor (2 or 4), or silence threshold in dB for [ToolKind.CutSilences]. */
    val factor: Double? = null,
    /** Spoken language for captions and filler words ("it", "en"); null detects it. */
    val language: String? = null,
    val captionPreset: CaptionPreset = CaptionPreset.Classic,
    /** Also cut filler words ("ehm", "uh") when cutting silences. */
    val fillers: Boolean = false,
    /** The whole picture fix wanted on the item for [ToolKind.Stabilize] and [ToolKind.RemoveBackground] (see [app.clapchat.shared.model.PictureFixes]). */
    val fix: app.clapchat.shared.model.PictureFix? = null,
)

@Serializable
enum class ToolState { @SerialName("queued") Queued, @SerialName("running") Running, @SerialName("done") Done, @SerialName("failed") Failed }

@Serializable
data class ToolJob(
    val id: String,
    val projectId: String,
    val request: ToolRequest,
    val state: ToolState,
    val progress: Double = 0.0,
    val message: String = "",
    val error: ApiError? = null,
    val result: ToolResult? = null,
    val createdAt: Long,
    /** About how long until it is done, once it runs; null when there is nothing to tell it by. */
    val etaSeconds: Long? = null,
)

/** What a [ToolRequest] would take, asked before starting it. */
@Serializable
data class ToolEstimate(
    val seconds: Long,
    /** The most space its files take on the server while it works. */
    val bytes: Long = 0,
    /** Why it cannot be done now, in plain words; null when it can. */
    val problem: String? = null,
)

/** What a tool produced, ready to become an edit. Only the fields of its kind are set. */
@Serializable
data class ToolResult(
    /** A new file for the clip (reverse, flip, denoise, slow motion) or the still of a freeze frame. */
    val asset: AssetRef? = null,
    /** Source window of the clip on [asset]. */
    val sourceInUs: Long = 0,
    val sourceOutUs: Long = 0,
    /** Speed for the clip on [asset]: 1 when the timing is baked into the file. */
    val speed: Double? = null,
    /** Source ranges to cut per clip id (silences, filler words). */
    val cuts: Map<String, List<SourceRange>> = emptyMap(),
    /** Captions in timeline time. */
    val captions: List<Caption> = emptyList(),
    /** Horizontal path of the frame per clip id, item-local times (automatic reframe). */
    val reframe: Map<String, List<Keyframe>> = emptyMap(),
    /** The same for clips taller than the frame, which can only move up and down. */
    val reframeY: Map<String, List<Keyframe>> = emptyMap(),
    /** Clips asked for but left as they were, with the reason in plain words. */
    val skipped: Map<String, String> = emptyMap(),
    /** Scale that makes the reframed clip fill the frame (1 = fill as is). */
    val reframeScale: Double = 1.0,
    /** One line for the user, e.g. "Removed 14 s of silence in 9 places". */
    val summary: String = "",
)

@Serializable
data class Caption(val text: String, val startUs: Long, val endUs: Long, val words: List<app.clapchat.shared.model.Word> = emptyList())

/**
 * What the server did with a project PUT based on an older revision: the `merge` field of the reply, beside the
 * saved project's own fields. Absent when the write was based on the latest revision.
 */
@Serializable
data class MergeReport(
    val baseRevision: Long,
    /** The revision the write was merged with. */
    val ontoRevision: Long,
    /** What others had changed since the base, in words; null when nothing. */
    val others: String? = null,
    /** Items (or project fields) both sides changed: this write's value replaced the other one there. */
    val replaced: List<String> = emptyList(),
    /** Items this write deleted that stay, because someone else edited them meanwhile. */
    val notDeleted: List<String> = emptyList(),
)

/** Every error body. [code] is stable for programs; [message] says what happened and what to do. */
@Serializable
data class ApiError(val code: String, val message: String)

object ErrorCodes {
    const val UNAUTHORIZED = "unauthorized"
    const val NOT_FOUND = "not_found"
    const val CONFLICT = "revision_conflict"
    const val BAD_REQUEST = "bad_request"
    const val ASSETS_NOT_READY = "assets_not_ready"
    const val ASSET_FAILED = "asset_failed"
    /** A linked original cannot be reached now, typically an unplugged disk; the same request works once it is back. */
    const val ORIGINAL_OFFLINE = "original_offline"
    const val EMPTY_TIMELINE = "empty_timeline"
    const val BACKEND_UNAVAILABLE = "backend_unavailable"
    /** The editor holds the project (a browser tab is open on it): export tools are hidden. */
    const val BACKEND_PROJECT_OPEN = "backend_project_open"
    const val BACKEND_FAILED = "backend_failed"
    /** An export stopped on request: a failed job with this code, so older apps still read it. */
    const val EXPORT_CANCELLED = "export_cancelled"
    /** The server's disk cannot hold what was asked for; the message says how much to free. */
    const val NO_SPACE = "no_space"
    const val TOOL_UNAVAILABLE = "tool_unavailable"
    /** A tool job stopped on request (`DELETE` on the job). */
    const val TOOL_CANCELLED = "tool_cancelled"
    const val TOOL_FAILED = "tool_failed"
    /** No agent brain is set up or logged in on the server; the message says how to set one up. */
    const val AGENT_UNAVAILABLE = "agent_unavailable"
    /** The agent is still answering the last message of this project. */
    const val AGENT_BUSY = "agent_busy"
    /** A turn ended without finishing: stopped, timed out or the brain failed. */
    const val AGENT_FAILED = "agent_failed"
    const val INTERNAL = "internal"
}

/** A saved project as the server returns it: the document plus the revision it now has. */
@Serializable
data class SavedProject(val project: Project)

/**
 * Payload of the pairing QR code and deep link: `clapchat://pair?url=...&url=...&token=...`. One server
 * can be reachable at several addresses (home network, VPN, public URL); the app tries them all.
 * A code with a single `url` (0.1) still reads.
 */
data class Pairing(val serverUrls: List<String>, val token: String) {
    constructor(serverUrl: String, token: String) : this(listOf(serverUrl), token)

    val serverUrl: String get() = serverUrls.first()

    fun toUri(): String = "$SCHEME://pair?" + serverUrls.joinToString("&") { "url=${encode(it)}" } + "&token=${encode(token)}"

    companion object {
        const val SCHEME = "clapchat"

        fun parse(uri: String): Pairing? = (read(uri) as? PairingRead.Ok)?.pairing

        /** Reads a scanned code or a deep link, saying what is wrong when it is not a usable pairing. */
        fun read(text: String): PairingRead {
            val t = text.trim()
            if (t.isEmpty()) return PairingRead.Bad(PairingProblem.Empty)
            val scheme = t.substringBefore("://", "").lowercase()
            if (scheme == "http" || scheme == "https") return PairingRead.Bad(PairingProblem.WebAddress)
            val rest = t.substringAfter("://")
            if (!rest.startsWith("pair?")) return PairingRead.Bad(PairingProblem.NotPairing)
            if (scheme != SCHEME) return PairingRead.Bad(PairingProblem.OldCode)
            val params = rest.removePrefix("pair?").split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to decode(it.substring(i + 1))
            }
            val urls = params.filter { it.first == "url" }.map { it.second.trim().trimEnd('/') }
                .filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
            val token = params.lastOrNull { it.first == "token" }?.second?.trim().orEmpty()
            if (urls.isEmpty()) return PairingRead.Bad(PairingProblem.NoAddress)
            if (token.isEmpty()) return PairingRead.Bad(PairingProblem.NoToken)
            return PairingRead.Ok(Pairing(urls, token))
        }

        private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

        private fun encode(s: String): String = buildString {
            for (b in s.encodeToByteArray()) {
                val c = (b.toInt() and 0xFF).toChar()
                if (c in UNRESERVED) append(c) else append('%').append(((b.toInt() and 0xFF) + 0x100).toString(16).substring(1).uppercase())
            }
        }

        private fun decode(s: String): String {
            val out = ArrayList<Byte>()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 <= s.lastIndex) {
                    out += s.substring(i + 1, i + 3).toInt(16).toByte(); i += 3
                } else {
                    out.addAll((if (c == '+') " " else c.toString()).encodeToByteArray().toList()); i++
                }
            }
            return out.toByteArray().decodeToString()
        }
    }
}

sealed interface PairingRead {
    data class Ok(val pairing: Pairing) : PairingRead
    data class Bad(val problem: PairingProblem) : PairingRead
}

/** Why a scanned code cannot pair the phone, in words that say what to do next. */
enum class PairingProblem(val message: String) {
    Empty("The code was read but holds nothing. Scan it again, closer and steady, or tap Enter by hand."),
    WebAddress("This code holds a web address, not a Clapchat pairing code. Scan the code your Clapchat server prints, or tap Enter by hand."),
    OldCode("This pairing code was made by an older version of the server. Print a new one with clapchat-server pair, then scan it."),
    NoAddress("This pairing code has no server address the phone can use. Set CLAPCHAT_PUBLIC_URLS on the server, print a new code and scan it."),
    NoToken("This pairing code has no token, so the server would refuse the phone. Print a new code on the server and scan it."),
    NotPairing("This is not a Clapchat pairing code. Scan the code your Clapchat server prints, or tap Enter by hand."),
}

/** The waveform format the server writes and the timeline draws. */
object Waveform {
    const val PER_SECOND = 50

    /** One byte from a peak amplitude 0..1: a square root, so quiet speech still shows. */
    fun level(peak: Double): Int = (kotlin.math.sqrt(peak.coerceIn(0.0, 1.0)) * 255).toInt()
}
