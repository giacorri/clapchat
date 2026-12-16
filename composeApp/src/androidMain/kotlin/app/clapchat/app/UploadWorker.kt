package app.clapchat.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.Addresses
import app.clapchat.shared.api.ClapchatClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.TimeUnit

/**
 * Uploads one picked file in chunks. It survives the app being closed, retries with backoff when the
 * network drops, and resumes from the byte the server already has.
 */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val token = inputData.getString(KEY_TOKEN) ?: return Result.failure()
        val assetId = inputData.getString(KEY_ASSET) ?: return Result.failure()
        val uri = Uri.parse(inputData.getString(KEY_URI) ?: return Result.failure())
        val name = inputData.getString(KEY_NAME) ?: "media"
        val mime = inputData.getString(KEY_MIME) ?: "application/octet-stream"
        val size = inputData.getLong(KEY_SIZE, 0)
        if (size <= 0) return Result.failure(workDataOf(KEY_ERROR to "The file is empty or unreadable"))
        // The app may have learned addresses since this upload was queued: use its current list too.
        val prefs = applicationContext.getSharedPreferences("clapchat", Context.MODE_PRIVATE)
        val urls = ((inputData.getString(KEY_URLS) ?: inputData.getString(KEY_URL) ?: "").split('\n') +
            (prefs.getString("urls", null)?.split('\n') ?: emptyList())).filter { it.isNotBlank() }.distinct()
        var lastGood = prefs.getString("lastGood", null)

        runCatching { setForeground(foreground(name, 0)) }
        val probeHttp = OkHttpClient.Builder().connectTimeout(Addresses.PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(Addresses.PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()
        var switches = 0
        while (true) {
            val url = Addresses.pick(urls, lastGood) { u -> withContext(Dispatchers.IO) { probe(probeHttp, u) } }
                ?: return if (runAttemptCount < 20) Result.retry() else Result.failure(workDataOf(KEY_ERROR to "The server could not be reached"))
            lastGood = url
            val client = ClapchatClient(url, token) { cfg -> HttpClient(OkHttp) { cfg(this) } }
            try {
                return upload(client, assetId, uri, name, mime, size)
            } catch (e: ApiException) {
                // A wrong offset means the server moved on: start again from what it reports.
                return if (e.status == 409 || e.status >= 500) Result.retry() else Result.failure(workDataOf(KEY_ERROR to e.error.message))
            } catch (e: java.io.FileNotFoundException) {
                return Result.failure(workDataOf(KEY_ERROR to "The file is no longer available on this phone"))
            } catch (e: Exception) {
                // The network changed under the upload (home Wi-Fi to mobile data): find the address
                // that answers now and resume from the server's offset, without waiting for a backoff.
                if (++switches > MAX_SWITCHES) return if (runAttemptCount < 20) Result.retry() else Result.failure(workDataOf(KEY_ERROR to (e.message ?: "Upload failed")))
                delay(1_500)
            } finally {
                client.close()
            }
        }
    }

    private suspend fun upload(client: ClapchatClient, assetId: String, uri: Uri, name: String, mime: String, size: Long): Result {
        var status = client.createUpload(CreateUpload(assetId, name, size, mime))
        var offset = status.offset
        report(offset, size, name)
        applicationContext.contentResolver.openInputStream(uri)?.use { input ->
            skipFully(input, offset)
            val buf = ByteArray(CHUNK)
            while (offset < size) {
                val n = readFully(input, buf)
                if (n <= 0) break
                status = client.uploadChunk(status.id, offset, if (n == buf.size) buf else buf.copyOf(n))
                offset = status.offset
                report(offset, size, name)
            }
        } ?: throw java.io.FileNotFoundException(uri.toString())
        return if (offset < size) Result.retry() else Result.success(workDataOf(KEY_SENT to size, KEY_TOTAL to size))
    }

    private var lastNotified = 0L

    private suspend fun report(sent: Long, total: Long, name: String) {
        setProgress(workDataOf(KEY_SENT to sent, KEY_TOTAL to total))
        val now = System.currentTimeMillis()
        if (now - lastNotified > 1000) {
            lastNotified = now
            runCatching { setForeground(foreground(name, (sent * 100 / total).toInt())) }
        }
    }

    private fun foreground(name: String, percent: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Uploads", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Uploading $name")
            .setProgress(100, percent, false)
            .setOngoing(true).setSilent(true)
            .build()
        val notificationId = 4100 + (id.hashCode() and 0xFFF)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else ForegroundInfo(notificationId, n)
    }

    private fun skipFully(input: java.io.InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val s = input.skip(left)
            if (s <= 0) { if (input.read() < 0) return; left-- } else left -= s
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    companion object {
        const val TAG = "upload"
        /** 0.1 queued uploads with one address; still read so they finish after an update. */
        const val KEY_URL = "url"
        const val KEY_URLS = "urls"; const val KEY_TOKEN = "token"; const val KEY_ASSET = "asset"; const val KEY_URI = "uri"
        const val KEY_NAME = "name"; const val KEY_MIME = "mime"; const val KEY_SIZE = "size"
        const val KEY_SENT = "sent"; const val KEY_TOTAL = "total"; const val KEY_ERROR = "error"
        private const val CHUNK = 4 * 1024 * 1024
        private const val MAX_SWITCHES = 8
        private const val CHANNEL = "uploads"

        fun enqueue(context: Context, s: ServerSettings, assetId: String, m: LocalMedia) {
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(KEY_URLS to s.urls.joinToString("\n"), KEY_TOKEN to s.token, KEY_ASSET to assetId, KEY_URI to m.uri,
                    KEY_NAME to m.name, KEY_MIME to m.mimeType, KEY_SIZE to m.size))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                .addTag(TAG).addTag("asset:$assetId")
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("upload-$assetId", ExistingWorkPolicy.KEEP, req)
        }
    }
}
