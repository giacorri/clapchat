package app.clapchat.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import kotlinx.coroutines.flow.StateFlow

/**
 * Where the app reaches its server: every address it was given (home network, VPN, public URL) and
 * the one that answered last. Empty until paired.
 */
data class ServerSettings(val urls: List<String> = emptyList(), val token: String = "", val lastGood: String? = null) {
    val paired: Boolean get() = urls.isNotEmpty() && token.isNotBlank()

    /** The address in use: the last one that answered, else the first. */
    val url: String get() = lastGood?.takeIf { it in urls } ?: urls.firstOrNull().orEmpty()
}

/** A file the user picked on the device, described before it is uploaded. */
data class LocalMedia(
    val uri: String,
    val name: String,
    val mimeType: String,
    val size: Long,
    val kind: MediaKind,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
)

data class UploadProgress(val assetId: String, val sent: Long, val total: Long, val done: Boolean, val failed: Boolean, val error: String? = null) {
    val fraction: Float get() = if (total <= 0) 0f else (sent.toFloat() / total).coerceIn(0f, 1f)
}

/** Everything the shared UI needs from the phone. One implementation per platform. */
interface Platform {
    val settings: StateFlow<ServerSettings>
    fun saveSettings(s: ServerSettings)

    fun client(s: ServerSettings): ClapchatClient

    /** True when [url] answers `/health` within [app.clapchat.shared.api.Addresses.PROBE_TIMEOUT_MS]. */
    /** This app's version name, e.g. "0.2.0". */
    val appVersion: String

    suspend fun reachable(url: String): Boolean

    /** Calls [onChange] whenever the phone joins or leaves a network (Wi-Fi at home, mobile data). */
    fun onNetworkChange(onChange: () -> Unit)

    /** Small key-value files kept on the device: cached projects and local media links. */
    fun readFile(name: String): String?
    fun writeFile(name: String, text: String)
    fun deleteFile(name: String)

    /** Opens the system picker; [onPicked] gets the chosen media, described. */
    fun pickMedia(kinds: Set<MediaKind>, onPicked: (List<LocalMedia>) -> Unit)

    /** Asks for the camera if needed, then opens the QR scanner. */
    fun scanQr(onResult: (ScanResult) -> Unit)

    /** Opens this app's page in the system settings, where a denied permission can be granted. */
    fun openAppSettings()

    /** Queues a background, resumable upload; it finds the address that answers by itself. */
    fun upload(settings: ServerSettings, assetId: String, media: LocalMedia)
    val uploads: StateFlow<Map<String, UploadProgress>>

    /** Saves a finished export to the gallery, reporting progress 0..1; returns a uri to open it. */
    suspend fun saveExportToGallery(client: ClapchatClient, exportId: String, fileName: String, progress: (Float) -> Unit): String
    fun openVideo(uri: String)

    suspend fun localThumbnail(uri: String): ImageBitmap?
    suspend fun decodeImage(bytes: ByteArray): ImageBitmap?

    /** The picture [source] shows at [atUs], no larger than a proxy's; null where this phone cannot read one. */
    suspend fun frame(source: MediaSource, atUs: Long): ImageBitmap? = null

    /** The video player for previews. */
    fun createPlayer(): PreviewPlayer

    /** Plays a library sound once to listen to it before adding it; null where this phone cannot. */
    fun createListener(): Listener? = null

    /** Records voice messages for the agent; null where this phone cannot, and the mic button is hidden. */
    val voice: VoiceRecorder? get() = null

    /** True when the system's "Remove animations" is on (animator scale 0): motion that only explains is skipped. */
    val animationsOff: Boolean get() = false
}

/** Hold-to-talk recording. One recording at a time; it stops by itself at [app.clapchat.shared.model.Limits.AGENT_VOICE_US]. */
interface VoiceRecorder {
    /** Starts recording, or says why not; the first time it asks for the microphone instead ([VoiceStart.Asked]). */
    fun start(onResult: (VoiceStart) -> Unit)
    /** Stops and returns what was recorded, or null when nothing usable was. */
    fun stop(): VoiceClip?
    /** Stops and throws the recording away (a voice message or a voice-over take). */
    fun cancel()

    /** Makes sure the microphone may be used, asking the first time; the answer comes back on the main thread. */
    fun allowMicrophone(onResult: (Boolean) -> Unit) = onResult(false)

    /**
     * Starts a voice-over take: studio quality, kept as a file for its upload. Call after [allowMicrophone];
     * false when the microphone could not start. It stops by itself at [app.clapchat.shared.model.Limits.VOICE_OVER_US].
     */
    fun startTake(): Boolean = false

    /** The loudest the take has been since the last call, 0..1 on the waveform's scale ([app.clapchat.shared.api.Waveform.level]). */
    fun level(): Float = 0f

    /** Stops the take and keeps it on the phone; null when nothing usable was recorded. */
    fun stopTake(): VoiceTake? = null
}

/** One sound at a time, played to the end once; a new [play] stops the one before. */
interface Listener {
    /** The id of what plays now, or null. */
    val playing: StateFlow<String?>
    /** How far it has played, 0..1. */
    val progress: StateFlow<Float>
    fun play(id: String, source: MediaSource)
    fun stop()
    fun release()
}

/** A voice-over take kept on the phone until it is uploaded: a file uri, its size and length. */
class VoiceTake(val uri: String, val sizeBytes: Long, val durationUs: Long, val mimeType: String = "audio/mp4")

enum class VoiceStart {
    Recording,
    /** The permission dialog was shown and the microphone is now allowed: the next hold records. */
    Asked,
    Denied,
    Failed,
}

class VoiceClip(val bytes: ByteArray, val mimeType: String, val durationUs: Long)

/** Plays the timeline from server proxies (or local files still uploading), with the cuts applied. */
interface PreviewPlayer {
    val positionUs: StateFlow<Long>
    val isPlaying: StateFlow<Boolean>
    /** Loads the timeline; cheap when only volumes or speeds changed. */
    fun setTimeline(project: Project, sources: (assetId: String) -> MediaSource?)
    fun play()
    fun pause()
    fun seekTo(timelineUs: Long)
    fun release()

    /**
     * On while the timeline moves under a finger or glides after it: every [seekTo] then waits for the picture of the one
     * before, and only the newest is kept, so the picture follows instead of standing still until the end.
     */
    fun setScrubbing(on: Boolean) {}

    /** Where to get a small picture of a file at a source time, to show while the timeline moves faster than its video arrives. */
    var stills: ((assetId: String, sourceUs: Long) -> Still?)?
        get() = null
        set(_) {}

    /** The level of everything the project plays, 0..1: lowered or silenced while a voice-over is recorded. */
    fun setProjectLevel(level: Float) {}

    /**
     * The picture [Surface] shows, as snapshot state; null until there is one. Around a cut or a jump it is not yet, or
     * already, the clip at [positionUs]: whoever places the surface goes by this, or one clip is stretched to the shape
     * of another.
     */
    val picture: PreviewPicture? get() = null

    /** The video, stretched to [modifier]'s size (the caller keeps the aspect); [colorMatrix] is a 4x5 matrix or null. */
    @Composable
    fun Surface(modifier: Modifier, colorMatrix: FloatArray? = null)

    /** True, as snapshot state, while [Layer] shows a picture of the overlay [itemId]; until then its still stands in. */
    fun layerShows(itemId: String): Boolean = false

    /** The video of the overlay [itemId] in step with the playhead, see-through where it is, stretched to [modifier]'s size. */
    @Composable
    fun Layer(itemId: String, modifier: Modifier, colorMatrix: FloatArray? = null) {}
}

/** The part [src] of [image], standing in for a picture the player is still waiting for. */
class Still(val image: ImageBitmap, val src: IntRect)

/** A clip's picture on the preview surface; [assetId] is the file it was drawn from, which an edit may have replaced since. */
data class PreviewPicture(val clipId: String, val assetId: String)

/**
 * [layer]: the file to play instead where the picture lies over others, for a see-through one; that file is [stacked],
 * colour above opacity. [keyframeEveryUs]: the file has a keyframe at every multiple of it (a server proxy), or 0 when
 * that is not known.
 */
data class MediaSource(
    val uri: String,
    val headers: Map<String, String> = emptyMap(),
    val isImage: Boolean = false,
    val keyframeEveryUs: Long = 0,
    val layer: MediaSource? = null,
    val stacked: Boolean = false,
)

sealed interface ScanResult {
    data class Scanned(val text: String) : ScanResult
    data object Cancelled : ScanResult
    data object NoCameraPermission : ScanResult
    data object NoCamera : ScanResult
}
