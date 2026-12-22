package app.clapchat.app.testing

import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import app.clapchat.app.LocalMedia
import app.clapchat.app.MediaSource
import app.clapchat.app.Platform
import app.clapchat.app.ScanResult
import app.clapchat.app.PreviewPlayer
import app.clapchat.app.ServerSettings
import app.clapchat.app.UploadProgress
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectJson
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The phone as the shared UI sees it, kept in memory: files, picks, uploads and the gallery. With a
 * [server] it is paired and every request goes to that in-memory server; without, it is unpaired.
 */
class FakePlatform(private val server: FakeServer? = null) : Platform {
    private val _settings = MutableStateFlow(if (server != null) ServerSettings(listOf(FakeServer.URL), "test-token", FakeServer.URL) else ServerSettings())
    override val settings: StateFlow<ServerSettings> = _settings
    override fun saveSettings(s: ServerSettings) { _settings.value = s }
    override fun client(s: ServerSettings): ClapchatClient =
        ClapchatClient(s.url, s.token) { config -> HttpClient(checkNotNull(server) { "unpaired" }.engine, config) }
    override val appVersion = "test"
    override suspend fun reachable(url: String) = server != null && url == FakeServer.URL
    override fun onNetworkChange(onChange: () -> Unit) = Unit

    val files = mutableMapOf<String, String>()
    override fun readFile(name: String) = synchronized(files) { files[name] }
    override fun writeFile(name: String, text: String) { synchronized(files) { files[name] = text } }
    override fun deleteFile(name: String) { synchronized(files) { files.remove(name) } }

    /** The project as the editor last saved it on the phone (every edit writes it at once). */
    fun savedProject(id: String): Project = ProjectJson.decode(checkNotNull(readFile("project-$id.json")) { "project $id was never saved" })

    /** What the next system picker returns; the picker asks are recorded in [pickRequests]. */
    var nextPick: List<LocalMedia> = emptyList()
    val pickRequests = mutableListOf<Set<MediaKind>>()
    override fun pickMedia(kinds: Set<MediaKind>, onPicked: (List<LocalMedia>) -> Unit) {
        pickRequests += kinds
        if (nextPick.isNotEmpty()) onPicked(nextPick)
    }

    override fun scanQr(onResult: (ScanResult) -> Unit) = onResult(ScanResult.Cancelled)
    override fun openAppSettings() {}

    private val _uploads = MutableStateFlow<Map<String, UploadProgress>>(emptyMap())
    override val uploads: StateFlow<Map<String, UploadProgress>> = _uploads
    val uploaded = mutableListOf<Pair<String, LocalMedia>>()
    override fun upload(settings: ServerSettings, assetId: String, media: LocalMedia) {
        uploaded += assetId to media
        server?.addAsset(assetId, media)
        _uploads.value = _uploads.value + (assetId to UploadProgress(assetId, media.size, media.size, done = true, failed = false))
    }

    /** Files saved to the gallery: uri to bytes. */
    val gallery = mutableMapOf<String, ByteArray>()
    override suspend fun saveExportToGallery(client: ClapchatClient, exportId: String, fileName: String, progress: (Float) -> Unit): String {
        val out = java.io.ByteArrayOutputStream()
        client.downloadExport(exportId, { buf, n -> out.write(buf, 0, n) }) { done, total -> if (total > 0) progress(done.toFloat() / total) }
        val uri = "content://media/external/video/media/${gallery.size + 1}"
        gallery[uri] = out.toByteArray()
        return uri
    }
    val opened = mutableListOf<String>()
    override fun openVideo(uri: String) { opened += uri }

    override suspend fun localThumbnail(uri: String): ImageBitmap? = null
    override suspend fun decodeImage(bytes: ByteArray): ImageBitmap? =
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()

    val players = mutableListOf<FakePlayer>()
    override fun createPlayer(): PreviewPlayer = FakePlayer().also { players += it }

    val listener = FakeListener()
    override fun createListener(): app.clapchat.app.Listener = listener

    /** The microphone: what [voice] does on the next hold. */
    val recorder = FakeVoice()
    override val voice: app.clapchat.app.VoiceRecorder = recorder
}

/** Listening in the Audio panel: remembers what was played; a test sets [progress] to show a sound part-way. */
class FakeListener : app.clapchat.app.Listener {
    override val playing = MutableStateFlow<String?>(null)
    override val progress = MutableStateFlow(0f)
    val played = mutableListOf<String>()
    override fun play(id: String, source: MediaSource) { played += id; playing.value = id; progress.value = 0f }
    override fun stop() { playing.value = null; progress.value = 0f }
    override fun release() = stop()
}

/** A player that only keeps its position; its picture is a fixed test card so screenshots are stable. */
class FakePlayer : PreviewPlayer {
    override val positionUs = MutableStateFlow(0L)
    override val isPlaying = MutableStateFlow(false)
    var timeline: Project? = null
    val seeks = mutableListOf<Long>()
    override fun setTimeline(project: Project, sources: (assetId: String) -> MediaSource?) { timeline = project }
    override fun play() { isPlaying.value = true }
    override fun pause() { isPlaying.value = false }
    override fun seekTo(timelineUs: Long) { seeks += timelineUs; positionUs.value = timelineUs }
    var scrubbing = false
        private set
    override fun setScrubbing(on: Boolean) { scrubbing = on }
    override fun release() = Unit

    @Composable
    override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) {
        Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF3A6EA5), Color(0xFFE0A458), Color(0xFF6BBF59)))))
    }
}

class FakeVoice : app.clapchat.app.VoiceRecorder {
    var next = app.clapchat.app.VoiceStart.Recording
    var recording = false
    var cancelled = 0
    override fun start(onResult: (app.clapchat.app.VoiceStart) -> Unit) { recording = next == app.clapchat.app.VoiceStart.Recording; onResult(next) }
    override fun stop(): app.clapchat.app.VoiceClip? {
        if (!recording) return null
        recording = false
        return app.clapchat.app.VoiceClip(ByteArray(2048) { 7 }, "audio/mp4", 1_500_000)
    }
    override fun cancel() { if (recording || taking) cancelled++; recording = false; taking = false }

    /** Whether the microphone is allowed when voice-over asks. */
    var allowed = true
    var taking = false
    /** How long the next take lasts. */
    var takeUs = 2_000_000L
    override fun allowMicrophone(onResult: (Boolean) -> Unit) = onResult(allowed)
    override fun startTake(): Boolean { taking = true; return true }
    override fun level() = if (taking) 0.6f else 0f
    override fun stopTake(): app.clapchat.app.VoiceTake? {
        if (!taking) return null
        taking = false
        return app.clapchat.app.VoiceTake("file:///takes/take-${++takes}.m4a", 32_000, takeUs)
    }
    private var takes = 0
}
