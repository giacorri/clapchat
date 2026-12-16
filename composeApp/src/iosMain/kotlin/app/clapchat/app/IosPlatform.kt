package app.clapchat.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.window.ComposeUIViewController
import app.clapchat.app.ui.App
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jetbrains.skia.Image
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIViewController

/**
 * iOS scaffold: settings, networking and image decoding work; picking, uploads, QR scanning and the
 * AVFoundation preview are stubs to fill in (see iosApp/README.md). Builds on macOS only.
 */
class IosPlatform : Platform {
    private val defaults = NSUserDefaults.standardUserDefaults
    private val _settings = MutableStateFlow(ServerSettings(
        (defaults.stringForKey("urls") ?: defaults.stringForKey("url") ?: "").split('\n').filter { it.isNotBlank() },
        defaults.stringForKey("token") ?: "", defaults.stringForKey("lastGood"),
    ))
    override val settings: StateFlow<ServerSettings> = _settings

    override fun saveSettings(s: ServerSettings) {
        defaults.setObject(s.urls.joinToString("\n"), "urls"); defaults.setObject(s.token, "token"); defaults.setObject(s.lastGood, "lastGood"); _settings.value = s
    }

    override fun client(s: ServerSettings) = ClapchatClient(s.url, s.token) { cfg -> HttpClient(Darwin) { cfg(this) } }

    override val appVersion: String = platform.Foundation.NSBundle.mainBundle.objectForInfoDictionaryKey("CFBundleShortVersionString") as? String ?: ""

    override suspend fun reachable(url: String): Boolean = ClapchatClient(url, "") { cfg -> HttpClient(Darwin) { cfg(this) } }.let { c -> try { c.health() } finally { c.close() } }

    // Network change notifications (NWPathMonitor) are part of the iOS work still to do.
    override fun onNetworkChange(onChange: () -> Unit) = Unit

    private val files = HashMap<String, String>()
    override fun readFile(name: String): String? = files[name] ?: defaults.stringForKey("file:$name")
    override fun writeFile(name: String, text: String) { files[name] = text; defaults.setObject(text, "file:$name") }
    override fun deleteFile(name: String) { files.remove(name); defaults.removeObjectForKey("file:$name") }

    override fun pickMedia(kinds: Set<MediaKind>, onPicked: (List<LocalMedia>) -> Unit) = Unit // TODO: PHPickerViewController
    override fun scanQr(onResult: (ScanResult) -> Unit) = onResult(ScanResult.NoCamera) // TODO: AVCaptureMetadataOutput
    override fun openAppSettings() {}
    override fun upload(settings: ServerSettings, assetId: String, media: LocalMedia) = Unit // TODO: background URLSession
    override val uploads: StateFlow<Map<String, UploadProgress>> = MutableStateFlow(emptyMap())
    override suspend fun saveExportToGallery(client: ClapchatClient, exportId: String, fileName: String, progress: (Float) -> Unit): String =
        throw UnsupportedOperationException("Saving to Photos is not implemented on iOS yet")
    override fun openVideo(uri: String) = Unit
    override suspend fun localThumbnail(uri: String): ImageBitmap? = null
    override suspend fun decodeImage(bytes: ByteArray): ImageBitmap? = runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
    override fun createPlayer(): PreviewPlayer = AvPreviewPlayer()
}

/** The AVFoundation preview behind the same interface as Android's Media3 player (stub). */
class AvPreviewPlayer : PreviewPlayer {
    override val positionUs: StateFlow<Long> = MutableStateFlow(0L)
    override val isPlaying: StateFlow<Boolean> = MutableStateFlow(false)
    override fun setTimeline(project: Project, sources: (String) -> MediaSource?) = Unit // TODO: AVMutableComposition
    override fun play() = Unit
    override fun pause() = Unit
    override fun seekTo(timelineUs: Long) = Unit
    override fun release() = Unit

    @Composable
    override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) { Box(modifier.background(Color.Black)) }
}

private fun Image.toComposeImageBitmap(): ImageBitmap = androidx.compose.ui.graphics.asComposeImageBitmap(org.jetbrains.skia.Bitmap.makeFromImage(this))

fun MainViewController(): UIViewController = ComposeUIViewController {
    App(AppModel(IosPlatform())) { _, _ -> }
}
