package app.clapchat.app

import android.content.Context
import android.net.ConnectivityManager
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/**
 * The server's preview files, kept on the phone: a drag across the timeline asks for a picture of another clip many times
 * a second, and over Wi-Fi each of those took a second or more. A file's address names its version
 * ([app.clapchat.shared.api.Asset.proxyVersion]), so what is kept never goes stale; the oldest leave when it is full.
 */
@OptIn(UnstableApi::class)
internal class ProxyCache private constructor(private val context: Context) {
    private val folder = File(context.cacheDir, "proxies")
    private val maxBytes = room(folder)
    private val cache = SimpleCache(folder, LeastRecentlyUsedCacheEvictor(maxBytes), StandaloneDatabaseProvider(context))

    /** The same file whichever address the server is reached at, at home or away. */
    private val keys = CacheKeyFactory { spec -> spec.key ?: keyOf(spec.uri.toString()) }

    /**
     * For playing: reads what is here, the rest from [http]; a full or broken disk only means playing from the network.
     * What it reads is kept only where [fetch] does not run: a file open for playing would hold back its download, and
     * with it all the others.
     */
    fun over(http: DefaultHttpDataSource.Factory): CacheDataSource.Factory =
        keeping(http).apply { if (!metered()) setCacheWriteDataSinkFactory(null) }

    private fun keeping(http: DefaultHttpDataSource.Factory) =
        CacheDataSource.Factory().setCache(cache).setCacheKeyFactory(keys).setUpstreamDataSourceFactory(http).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private fun metered() = (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered

    /**
     * Brings [uris] here in order, one at a time so that the first ones are soon whole, until they are all in or the cache
     * would push out its own files.
     * Not on a connection paid by use: there only what is played is downloaded.
     */
    fun fetch(scope: CoroutineScope, uris: List<String>, http: DefaultHttpDataSource.Factory): Job = scope.launch(Dispatchers.IO) {
        if (metered()) return@launch
        var kept = 0L
        for (uri in uris.distinct()) {
            if (!isActive || kept > maxBytes * 3 / 4) break
            kept += bring(uri, keeping(http).createDataSourceForDownloading())
        }
    }

    private suspend fun bring(uri: String, source: CacheDataSource): Long = coroutineScope {
        val key = keyOf(uri)
        val writer = CacheWriter(source, DataSpec.Builder().setUri(uri.toUri()).setKey(key).build(), null, null)
        // The write blocks its thread and only stops when told.
        val stop = launch(Dispatchers.Default) { try { awaitCancellation() } finally { writer.cancel() } }
        // A file that cannot be fetched now is played from the network, which reports its own errors.
        try { writer.cache() } catch (_: IOException) { }
        stop.cancel()
        cache.getCachedBytes(key, 0, ContentMetadata.getContentLength(cache.getContentMetadata(key)).coerceAtLeast(0))
    }

    companion object {
        /**
         * What the previews may take: a quarter of what the phone would have free without them, so a long project fits on
         * an empty phone and a full one keeps its space. Android also empties cache folders when it runs out.
         */
        internal fun share(freeBytes: Long, keptBytes: Long): Long = (freeBytes + keptBytes) / 4

        private fun room(folder: File): Long {
            folder.mkdirs()
            return share(folder.usableSpace, folder.walk().filter { it.isFile }.sumOf { it.length() })
        }

        internal fun keyOf(uri: String): String = uri.toUri().let { "${it.path}?${it.query.orEmpty()}" }

        @Volatile private var shared: ProxyCache? = null

        /** One for the app: two caches must never share a folder. */
        fun of(context: Context): ProxyCache = shared ?: synchronized(this) { shared ?: ProxyCache(context.applicationContext).also { shared = it } }
    }
}
