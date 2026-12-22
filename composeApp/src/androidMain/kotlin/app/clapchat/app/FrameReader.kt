package app.clapchat.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/** Longest side of a frame read for the preview, a proxy's in 9:16. */
private const val LONGEST = 960
private const val TIMEOUT_MS = 10_000

/** One picture of [source] at [atUs], from the server's proxy or the phone's own file; null when it cannot be read. */
internal suspend fun readFrame(context: Context, source: MediaSource, atUs: Long): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching { if (source.isImage) photo(context, source) else videoFrame(context, source, atUs) }.getOrNull()?.asImageBitmap()
}

private val MediaSource.isRemote get() = uri.startsWith("http", ignoreCase = true)

private fun videoFrame(context: Context, source: MediaSource, atUs: Long): Bitmap? {
    val r = MediaMetadataRetriever()
    try {
        if (source.isRemote) r.setDataSource(source.uri, source.headers) else r.setDataSource(context, Uri.parse(source.uri))
        fun side(key: Int) = r.extractMetadata(key)?.toIntOrNull() ?: 0
        val longest = max(side(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), side(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
        return if (longest > LONGEST && Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST, LONGEST, LONGEST)
        else r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST)
    } finally {
        r.release()
    }
}

private fun photo(context: Context, source: MediaSource): Bitmap? {
    val bytes = if (source.isRemote) {
        val c = URL(source.uri).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = TIMEOUT_MS; c.readTimeout = TIMEOUT_MS
            source.headers.forEach(c::setRequestProperty)
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    } else context.contentResolver.openInputStream(Uri.parse(source.uri))?.use { it.readBytes() } ?: return null
    fun sample(width: Int, height: Int) = (max(width, height).toDouble() / LONGEST).roundToInt().coerceAtLeast(1)
    // ImageDecoder turns a photo the way the camera was held; BitmapFactory leaves it as stored.
    if (Build.VERSION.SDK_INT >= 28) return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { d, info, _ ->
        d.setTargetSampleSize(sample(info.size.width, info.size.height))
    }
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample(size.outWidth, size.outHeight) })
}
