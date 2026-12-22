package app.clapchat.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.clapchat.shared.api.Addresses
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.model.MediaKind
import com.google.zxing.client.android.Intents
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/** True when `url/health` answers 200 on [http]; used to pick among a server's addresses. */
fun probe(http: okhttp3.OkHttpClient, url: String): Boolean = runCatching {
    http.newCall(okhttp3.Request.Builder().url(url.trimEnd('/') + "/health").build()).execute().use { it.isSuccessful }
}.getOrDefault(false)

/** The Android side of [Platform]. Lives as long as the activity; launchers are registered at creation. */
class AndroidPlatform(
    private val activity: ComponentActivity,
    /** Gets a scan whose screen is gone: the activity was recreated while the scanner was open. */
    private val onLateScan: (String) -> Unit = {},
) : Platform {
    private val context: Context = activity.applicationContext
    private val prefs = context.getSharedPreferences("clapchat", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _settings = MutableStateFlow(loadSettings())
    override val settings: StateFlow<ServerSettings> = _settings

    override val voice: VoiceRecorder = AndroidVoiceRecorder(activity)

    /** 0.1 kept one "url"; it becomes the only address until the server sends its list. */
    private fun loadSettings(): ServerSettings {
        val urls = prefs.getString("urls", null)?.split('\n')?.filter { it.isNotBlank() }
            ?: listOfNotNull(prefs.getString("url", null)?.takeIf { it.isNotBlank() })
        return ServerSettings(urls, prefs.getString("token", "") ?: "", prefs.getString("lastGood", null))
    }

    override fun saveSettings(s: ServerSettings) {
        prefs.edit().putString("urls", s.urls.joinToString("\n")).putString("token", s.token).putString("lastGood", s.lastGood).remove("url").apply()
        _settings.value = s
    }

    override fun client(s: ServerSettings): ClapchatClient = ClapchatClient(s.url, s.token) { cfg -> HttpClient(OkHttp) { cfg(this) } }

    private val probeHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(Addresses.PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .callTimeout(Addresses.PROBE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    override val animationsOff: Boolean
        get() = android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    override val appVersion: String by lazy {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: ""
    }

    override suspend fun reachable(url: String): Boolean = withContext(Dispatchers.IO) { probe(probeHttp, url) }

    override fun onNetworkChange(onChange: () -> Unit) {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        // Fires on every network gained, lost or changed; a short debounce lets the new route settle.
        var pending: kotlinx.coroutines.Job? = null
        val fire = { pending?.cancel(); pending = scope.launch { kotlinx.coroutines.delay(800); onChange() } }
        cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) { fire() }
            override fun onLost(network: android.net.Network) { fire() }
            override fun onLinkPropertiesChanged(network: android.net.Network, lp: android.net.LinkProperties) { fire() }
        })
    }

    private val dir = File(context.filesDir, "clapchat").apply { mkdirs() }
    override fun readFile(name: String): String? = File(dir, name).takeIf { it.exists() }?.readText()
    override fun writeFile(name: String, text: String) {
        val tmp = File(dir, "$name.tmp"); tmp.writeText(text); tmp.renameTo(File(dir, name))
    }
    override fun deleteFile(name: String) { File(dir, name).delete() }

    // --- pickers -------------------------------------------------------------------------------

    private var onPicked: ((List<LocalMedia>) -> Unit)? = null
    private val visualPicker: ActivityResultLauncher<PickVisualMediaRequest> =
        activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris -> deliver(uris) }
    private val audioPicker: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> deliver(listOfNotNull(uri)) }
    private var onScanned: ((ScanResult) -> Unit)? = null
    private val scanner = activity.registerForActivityResult(ScanContract()) { r ->
        val result = when {
            r.contents != null -> ScanResult.Scanned(r.contents)
            r.originalIntent?.hasExtra(Intents.Scan.MISSING_CAMERA_PERMISSION) == true -> ScanResult.NoCameraPermission
            else -> ScanResult.Cancelled
        }
        val cb = onScanned
        onScanned = null
        // Never the text: a pairing code carries the token.
        android.util.Log.i("ClapchatScan", "result=${result::class.simpleName} chars=${r.contents?.length ?: 0} screenAlive=${cb != null}")
        if (cb != null) cb(result) else if (result is ScanResult.Scanned) onLateScan(result.text)
    }
    private val cameraPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchScanner() else { onScanned?.invoke(ScanResult.NoCameraPermission); onScanned = null }
    }

    private fun deliver(uris: List<Uri>) {
        val cb = onPicked ?: return
        onPicked = null
        if (uris.isEmpty()) return
        scope.launch {
            val media = withContext(Dispatchers.IO) { uris.mapNotNull { describe(it) } }
            cb(media)
        }
    }

    override fun pickMedia(kinds: Set<MediaKind>, onPicked: (List<LocalMedia>) -> Unit) {
        this.onPicked = onPicked
        if (kinds == setOf(MediaKind.Audio)) audioPicker.launch(arrayOf("audio/*"))
        else visualPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    override fun scanQr(onResult: (ScanResult) -> Unit) {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) return onResult(ScanResult.NoCamera)
        onScanned = onResult
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchScanner()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun launchScanner() {
        val options = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false).setOrientationLocked(false)
            .setPrompt("Scan the code printed by your Clapchat server")
        DebugScan.activity(context)?.let { options.setCaptureActivity(it) }
        scanner.launch(options)
    }

    override fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        runCatching { activity.startActivity(intent) }
    }

    /** Reads what the timeline needs to show the clip before the server has it. */
    private fun describe(uri: Uri): LocalMedia? = runCatching {
        // Keep access across restarts: the upload may resume later in the background.
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val cr = context.contentResolver
        val mime = cr.getType(uri) ?: "application/octet-stream"
        var name = "media"; var size = 0L
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) { name = c.getString(0) ?: name; size = c.getLong(1) }
        }
        val kind = when { mime.startsWith("image/") -> MediaKind.Image; mime.startsWith("audio/") -> MediaKind.Audio; else -> MediaKind.Video }
        if (kind == MediaKind.Image) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            // The decoder gives the stored size; a phone photo is often stored lying down with a turn in its EXIF.
            val turned = runCatching {
                cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
            }.getOrNull() in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
            LocalMedia(uri.toString(), name, mime, size, kind, 0, if (turned) o.outHeight else o.outWidth, if (turned) o.outWidth else o.outHeight, false)
        } else {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, uri)
                val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot % 180 == 90) { val t = w; w = h; h = t }
                val audio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes" || kind == MediaKind.Audio
                LocalMedia(uri.toString(), name, mime, size, kind, dur * 1000, w, h, audio)
            } finally { r.release() }
        }
    }.getOrNull()

    // --- uploads ------------------------------------------------------------------------------

    private val _uploads = MutableStateFlow<Map<String, UploadProgress>>(emptyMap())
    override val uploads: StateFlow<Map<String, UploadProgress>> = _uploads

    init {
        scope.launch {
            WorkManager.getInstance(context).getWorkInfosByTagFlow(UploadWorker.TAG).collect { infos ->
                _uploads.value = infos.mapNotNull { info ->
                    val asset = info.tags.firstOrNull { it.startsWith("asset:") }?.removePrefix("asset:") ?: return@mapNotNull null
                    val data = if (info.state.isFinished) info.outputData else info.progress
                    val total = data.getLong(UploadWorker.KEY_TOTAL, 0)
                    val sent = data.getLong(UploadWorker.KEY_SENT, if (info.state == WorkInfo.State.SUCCEEDED) total else 0)
                    asset to UploadProgress(asset, sent, total, info.state == WorkInfo.State.SUCCEEDED, info.state == WorkInfo.State.FAILED,
                        data.getString(UploadWorker.KEY_ERROR))
                }.toMap()
            }
        }
    }

    override fun upload(settings: ServerSettings, assetId: String, media: LocalMedia) = UploadWorker.enqueue(context, settings, assetId, media)

    // --- export to gallery -----------------------------------------------------------------------

    override suspend fun saveExportToGallery(client: ClapchatClient, exportId: String, fileName: String, progress: (Float) -> Unit): String = withContext(Dispatchers.IO) {
        val (uri, out) = openGalleryOutput(fileName)
        try {
            out.use { o -> client.downloadExport(exportId, { b, n -> o.write(b, 0, n) }) { done, total -> if (total > 0) progress(done.toFloat() / total) } }
            if (Build.VERSION.SDK_INT >= 29) {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }
            uri.toString()
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun openGalleryOutput(fileName: String): Pair<Uri, OutputStream> {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Clapchat")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: error("The gallery refused the file")
            return uri to (context.contentResolver.openOutputStream(uri) ?: error("Cannot write to the gallery"))
        }
        // Android 8-9: the app's own Movies folder, shared through a FileProvider.
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "Clapchat").apply { mkdirs() }
        val file = File(dir, fileName)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        return uri to file.outputStream()
    }

    override fun openVideo(uri: String) {
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }
    }

    override suspend fun localThumbnail(uri: String): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val u = Uri.parse(uri)
            if (Build.VERSION.SDK_INT >= 29) context.contentResolver.loadThumbnail(u, Size(320, 320), null).asImageBitmap()
            else MediaMetadataRetriever().run { setDataSource(context, u); getFrameAtTime(0)?.asImageBitmap().also { release() } }
        }.getOrNull()
    }

    override suspend fun decodeImage(bytes: ByteArray): ImageBitmap? = withContext(Dispatchers.Default) {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }

    override suspend fun frame(source: MediaSource, atUs: Long): ImageBitmap? = readFrame(context, source, atUs)

    override fun createPlayer(): PreviewPlayer = ExoPreviewPlayer(context).also { it.followLifecycle(activity.lifecycle) }

    override fun createListener(): Listener = AndroidListener(context)
}
