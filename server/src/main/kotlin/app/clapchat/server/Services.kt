package app.clapchat.server

import app.clapchat.server.backend.BackendException
import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.backend.RenderRequest
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ExportJob
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.UploadStatus
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize

class ApiFailure(val status: Int, val error: ApiError) : Exception(error.message)

fun notFound(what: String) = ApiFailure(404, ApiError(ErrorCodes.NOT_FOUND, "$what not found"))
fun badRequest(msg: String) = ApiFailure(400, ApiError(ErrorCodes.BAD_REQUEST, msg))

/** Resumable uploads (create, then PATCH chunks at an offset) and the processing that follows them. */
class AssetService(private val config: Config, private val store: Store, private val media: Media) {
    private val log = LoggerFactory.getLogger(AssetService::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val locks = HashMap<String, Mutex>()
    /** Proxies are CPU-heavy: one at a time keeps the server responsive. */
    private val processing = Mutex()

    fun create(req: CreateUpload): UploadStatus {
        Store.safe(req.assetId) ?: throw badRequest("Invalid asset id")
        if (req.size <= 0 || req.size > config.maxUploadBytes) throw badRequest("File size must be between 1 byte and ${config.maxUploadBytes} bytes")
        // Re-creating the upload of an asset resumes the existing one instead of starting over.
        store.asset(req.assetId)?.let { existing ->
            val up = store.upload(req.assetId)
            return UploadStatus(req.assetId, req.assetId, existing.asset.size, up?.let { offset(it.id) } ?: existing.asset.size, up == null)
        }
        val ext = extension(req.name, req.mimeType)
        val record = UploadRecord(req.assetId, req.assetId, req.name, req.size, req.mimeType, ext)
        store.saveUpload(record)
        store.saveAsset(AssetRecord(Asset(req.assetId, req.name, kindFromMime(req.mimeType), req.size, AssetState.Uploading), ext))
        return status(record)
    }

    fun status(id: String): UploadStatus {
        val up = store.upload(id)
        if (up != null) return status(up)
        val asset = store.asset(id)?.asset ?: throw notFound("Upload")
        return UploadStatus(id, id, asset.size, asset.size, true)
    }

    private fun status(up: UploadRecord) = UploadStatus(up.id, up.assetId, up.size, offset(up.id), false)

    private fun offset(id: String): Long = store.uploadPart(id).let { if (it.exists()) it.fileSize() else 0L }

    /** Appends a chunk written at [offset]; a mismatched offset returns 409 with the server's offset. */
    suspend fun append(id: String, offset: Long, body: InputStream): UploadStatus {
        val lock = synchronized(locks) { locks.getOrPut(id) { Mutex() } }
        return lock.withLock {
            val up = store.upload(id) ?: return@withLock status(id)
            val part = store.uploadPart(id)
            val current = offset(id)
            if (offset != current) throw ApiFailure(409, ApiError(ErrorCodes.CONFLICT, "Upload is at byte $current, not $offset"))
            withContext(Dispatchers.IO) {
                Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var total = current
                    while (true) {
                        val n = body.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > up.size) throw badRequest("More bytes than the declared size")
                        out.write(buf, 0, n)
                    }
                }
            }
            val now = offset(id)
            if (now == up.size) finish(up)
            UploadStatus(up.id, up.assetId, up.size, now, now == up.size)
        }
    }

    private fun finish(up: UploadRecord) {
        val record = store.asset(up.assetId) ?: return
        val target = store.original(record)
        Files.move(store.uploadPart(up.id), target, StandardCopyOption.REPLACE_EXISTING)
        store.deleteUpload(up.id)
        store.saveAsset(record.copy(asset = record.asset.copy(state = AssetState.Processing)))
        scope.launch { process(up.assetId) }
    }

    /** Probes the original and makes the proxy, thumbnail and filmstrip. */
    suspend fun process(assetId: String) = processing.withLock {
        val record = store.asset(assetId) ?: return@withLock
        val original = store.original(record)
        try {
            val probe = media.probe(original)
            val cache = store.assetCache(assetId)
            media.makeThumbnail(original, probe, cache.resolve("thumbnail.jpg"))
            media.makeFilmstrip(original, probe, cache.resolve("filmstrip.jpg"))
            media.makeProxy(original, probe, cache.resolve("proxy.mp4"))
            if (probe.hasAudio) runCatching { media.makeWaveform(original, cache.resolve(WAVEFORM)) }
                .onFailure { log.warn("Asset {}: no waveform ({})", assetId, it.message) }
            store.saveAsset(record.copy(proxyVersion = Media.PROXY_VERSION, asset = record.asset.copy(
                kind = probe.kind, state = AssetState.Ready, durationUs = probe.durationUs,
                width = probe.width, height = probe.height, hasAudio = probe.hasAudio, error = null,
            )))
            log.info("Asset {} ready ({} {} us)", assetId, probe.kind, probe.durationUs)
        } catch (e: Exception) {
            log.warn("Asset {} failed: {}", assetId, e.message)
            store.saveAsset(record.copy(asset = record.asset.copy(state = AssetState.Failed, error = e.message ?: "Processing failed")))
        }
    }

    /** The waveform file of a ready asset with sound, made now for media processed before waveforms existed. */
    suspend fun waveform(assetId: String): Path? {
        val record = store.asset(assetId)?.takeIf { it.asset.state == AssetState.Ready && it.asset.hasAudio } ?: return null
        val file = store.assetCache(assetId).resolve(WAVEFORM)
        if (!file.exists()) processing.withLock { if (!file.exists()) runCatching { media.makeWaveform(store.original(record), file) } }
        return file.takeIf { it.exists() }
    }

    /** Picks up uploads finished before a restart whose processing never completed. */
    fun resume() {
        // Failed ones too: a server update may have fixed what made them fail.
        store.assets().filter { (it.asset.state == AssetState.Processing || it.asset.state == AssetState.Failed) && store.original(it).exists() }.forEach { scope.launch { process(it.asset.id) } }
        scope.launch { refreshProxies() }
    }

    /**
     * Makes again the video proxies an older server made another way. The old one plays until the new one takes its place;
     * they queue one by one, so an upload waits for one of them at most.
     */
    internal suspend fun refreshProxies() {
        val old = store.assets().filter { it.hasOldProxy() }
        if (old.isEmpty()) return
        log.info("Making {} preview proxies again", old.size)
        val made = old.count { refreshProxy(it.asset.id) }
        log.info("Made {} of {} preview proxies again", made, old.size)
    }

    private fun AssetRecord.hasOldProxy() =
        asset.state == AssetState.Ready && asset.kind == MediaKind.Video && proxyVersion < Media.PROXY_VERSION && store.original(this).exists()

    private suspend fun refreshProxy(assetId: String): Boolean = processing.withLock {
        val record = store.asset(assetId)?.takeIf { it.hasOldProxy() } ?: return@withLock false
        try {
            val original = store.original(record)
            media.makeProxy(original, media.probe(original), store.assetCache(assetId).resolve("proxy.mp4"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Asset {}: the old proxy stays ({})", assetId, e.message)
            return@withLock false
        }
        // Deleted while its proxy was being made: nothing of it may stay behind.
        val now = store.asset(assetId) ?: run { store.deleteAsset(assetId); return@withLock false }
        store.saveAsset(now.copy(proxyVersion = Media.PROXY_VERSION))
        true
    }

    companion object {
        const val WAVEFORM = "waveform.bin"

        fun kindFromMime(mime: String): MediaKind = when {
            mime.startsWith("image/") -> MediaKind.Image
            mime.startsWith("audio/") -> MediaKind.Audio
            else -> MediaKind.Video
        }

        fun extension(name: String, mime: String): String {
            val fromName = name.substringAfterLast('.', "").lowercase().takeIf { it.matches(Regex("[a-z0-9]{2,5}")) }
            return fromName ?: when (mime) {
                "video/mp4" -> "mp4"; "video/quicktime" -> "mov"; "video/webm" -> "webm"; "video/3gpp" -> "3gp"
                "image/jpeg" -> "jpg"; "image/png" -> "png"; "image/webp" -> "webp"; "image/heic" -> "heic"
                "audio/mpeg" -> "mp3"; "audio/mp4", "audio/aac" -> "m4a"; "audio/ogg" -> "ogg"; "audio/wav", "audio/x-wav" -> "wav"
                else -> "bin"
            }
        }
    }
}

/** Export jobs: queued and rendered one at a time by the configured backend. */
class ExportService(private val store: Store, private val backend: EditingBackend, private val media: Media, private val curves: SpeedCurves) {
    private val log = LoggerFactory.getLogger(ExportService::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<String>(Channel.UNLIMITED)
    /** Settings of queued jobs; a restart fails them anyway, so memory is enough. */
    private val requests = java.util.concurrent.ConcurrentHashMap<String, ExportRequest>()

    init {
        // Jobs interrupted by a restart are failed, not silently resumed with a stale timeline.
        store.exports().filter { it.state != ExportState.Done && it.state != ExportState.Failed }.forEach {
            store.saveExport(it.copy(state = ExportState.Failed, error = ApiError(ErrorCodes.INTERNAL, "The server restarted during the export. Export again.")))
        }
        scope.launch {
            for (id in queue) {
                // Lazy, so the job is in [running] before it can read the store: cancel() always finds one or the other.
                val render = scope.launch(start = CoroutineStart.LAZY) { run(id) }
                running[id] = render
                render.join()
                running.remove(id)
            }
        }
    }

    /** The render under way, by export id; queued jobs are only in the store. */
    private val running = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Stops a queued or running export: the backend's render is cancelled (it stops its own work, see
     * [EditingBackend.render]) and any partial file is deleted. A finished job is returned unchanged.
     */
    suspend fun cancel(id: String): ExportJob {
        val job = store.export(id) ?: throw notFound("Export")
        if (job.state == ExportState.Done || job.state == ExportState.Failed) return job
        requests.remove(id)
        running[id]?.let { render ->
            if (withTimeoutOrNull(CANCEL_WAIT_MS) { render.cancelAndJoin() } == null) log.warn("Export {} did not stop within {} ms", id, CANCEL_WAIT_MS)
        }
        // Still queued, or the backend is slow to stop: the job ends here either way.
        val now = store.export(id) ?: job
        if (now.state != ExportState.Done && now.state != ExportState.Failed) store.saveExport(cancelled(now))
        deleteOutput(id)
        log.info("Export {} cancelled", id)
        return store.export(id) ?: job
    }

    private fun cancelled(job: ExportJob) = job.copy(
        state = ExportState.Failed, message = "Cancelled", etaSeconds = null,
        error = ApiError(ErrorCodes.EXPORT_CANCELLED, "The export was cancelled."),
    )

    private fun deleteOutput(id: String) {
        val output = store.exportFile(id)
        output.deleteIfExists()
        output.resolveSibling(output.fileName.toString() + ".part").deleteIfExists()
    }

    fun start(project: Project, req: ExportRequest): ExportJob {
        val clips = TimelineOps.clips(project)
        if (clips.isEmpty()) throw ApiFailure(400, ApiError(ErrorCodes.EMPTY_TIMELINE, "The timeline is empty: add a clip first."))
        val needed = neededAssets(project)
        needed.mapNotNull { store.asset(it)?.asset }.firstOrNull { it.state == AssetState.Failed }?.let {
            throw ApiFailure(422, ApiError(ErrorCodes.ASSET_FAILED, "The server could not read ${it.name}. Remove it from the timeline and add it again."))
        }
        val notReady = needed.count { store.asset(it)?.asset?.state != AssetState.Ready }
        if (notReady > 0) throw ApiFailure(409, ApiError(ErrorCodes.ASSETS_NOT_READY,
            "$notReady clip(s) are still uploading or processing. Export when they are ready."))
        val job = ExportJob(
            id = newId(), projectId = project.id, projectRevision = project.revision, state = ExportState.Queued,
            progress = 0.0, message = "Waiting to start", createdAt = System.currentTimeMillis(),
        )
        store.saveExport(job)
        requests[job.id] = req
        queue.trySend(job.id)
        return job
    }

    private suspend fun run(id: String) {
        var job = store.export(id) ?: return
        if (job.state != ExportState.Queued) return
        val stored = store.project(job.projectId)
        if (stored == null) { store.saveExport(job.copy(state = ExportState.Failed, error = ApiError(ErrorCodes.NOT_FOUND, "Project deleted"))); return }
        val started = System.currentTimeMillis()
        try {
            val needed = neededAssets(stored)
            val assets = needed.associateWith { a ->
                val r = store.asset(a) ?: throw BackendException(ErrorCodes.ASSETS_NOT_READY, "A clip's media is missing on the server")
                RenderAsset(r.asset, store.original(r), r.ext)
            }.toMutableMap()
            // Sound taken out of a clip plays from the clip's video, and a mono sound file would come out quieter than
            // the preview plays it: renderers get such sounds as a stereo audio file of their own (Media.extractAudio).
            val heard = (TimelineOps.sounds(stored) + listOfNotNull(TimelineOps.music(stored))).map { it.assetId }.toSet()
            for (id in heard) {
                val source = assets[id] ?: continue
                if (source.asset.kind != MediaKind.Video && media.audioChannels(source.original) != 1) continue
                val copy = store.audioCopy(id)
                media.extractAudio(source.original, copy)
                val key = RenderRequest.audioKey(id)
                assets[key] = RenderAsset(source.asset.copy(id = key, kind = MediaKind.Audio, width = 0, height = 0, hasAudio = true), copy, "m4a")
            }
            val fitted = TimelineOps.fitToMedia(stored, assets.mapValues { it.value.asset.durationUs })
            job = job.copy(state = ExportState.Preparing, message = "Preparing")
            store.saveExport(job)
            val output = store.exportFile(id)
            val req = requests.remove(id) ?: ExportRequest()
            val fps = req.fps ?: fitted.fps
            // Speed curves are worked into the media first and take a share of the bar of their own.
            val curved = TimelineOps.hasSpeedCurves(fitted)
            val share = if (curved) CURVES_SHARE else 0.0
            val own = currentCoroutineContext()[Job]
            var said = 0.0
            val project = curves.bake(fitted, assets, fps) { f ->
                // Told from ffmpeg's reader: a cancelled job must keep its cancelled state.
                if (f - said >= 0.02 && own?.isActive != false) { said = f; job = job.copy(message = "Preparing the speed curves", progress = share * f); store.saveExport(job) }
            }
            val bitrate = req.videoBitrate ?: req.targetSizeBytes?.let { bitrateFor(it, TimelineOps.totalDurationUs(project)) }
            val result = backend.render(RenderRequest(project, assets, req.shortSide.coerceIn(360, backend.maxExportShortSide), fps,
                videoBitrate = bitrate, output = output, hadSpeedCurves = curved)) { p ->
                // A cancelled job must not write progress over its cancelled state.
                currentCoroutineContext().ensureActive()
                val elapsed = (System.currentTimeMillis() - started) / 1000.0
                val eta = if (p.fraction > 0.2) ((elapsed / p.fraction) * (1 - p.fraction)).toLong() else null
                job = job.copy(
                    state = if (p.fraction < 0.18) ExportState.Preparing else if (p.fraction < 0.94) ExportState.Rendering else ExportState.Finishing,
                    progress = share + (1 - share) * p.fraction, message = p.message, etaSeconds = eta,
                )
                store.saveExport(job)
            }
            job = job.copy(
                state = ExportState.Done, progress = 1.0, etaSeconds = 0, message = "Ready to download",
                sizeBytes = output.fileSize(), durationUs = TimelineOps.totalDurationUs(project),
                fileName = fileName(project), warnings = result.warnings,
            )
            log.info("Export {} done in {} s", id, (System.currentTimeMillis() - started) / 1000)
        } catch (e: CancellationException) {
            deleteOutput(id)
            store.saveExport(cancelled(job))
            throw e
        } catch (e: BackendException) {
            log.warn("Export {} failed: {} {}", id, e.code, e.message)
            store.exportFile(id).deleteIfExists()
            job = job.copy(state = ExportState.Failed, error = ApiError(e.code, e.message ?: "Export failed"), etaSeconds = null)
        } catch (e: Exception) {
            log.error("Export {} crashed", id, e)
            store.exportFile(id).deleteIfExists()
            job = job.copy(state = ExportState.Failed, error = ApiError(ErrorCodes.INTERNAL, "Export failed: ${e.message}"), etaSeconds = null)
        }
        store.saveExport(job)
    }

    companion object {
        /** How long a cancel waits for the backend to stop before it gives up waiting. */
        const val CANCEL_WAIT_MS = 20_000L
        private const val CURVES_SHARE = 0.2

        /** Every asset the render reads: clips, overlays, music and sounds. */
        fun neededAssets(p: Project): Set<String> =
            (TimelineOps.clips(p).map { it.assetId } + TimelineOps.overlays(p).map { it.assetId } + listOfNotNull(TimelineOps.music(p)?.assetId) +
                TimelineOps.sounds(p).map { it.assetId } + TimelineOps.stickers(p).map { it.assetId }).toSet()

        /** Video bitrate that lands a file near [bytes], leaving room for audio and the container. */
        fun bitrateFor(bytes: Long, durationUs: Long): Long {
            val seconds = (durationUs / 1e6).coerceAtLeast(1.0)
            return ((bytes * 8 * 0.92 / seconds) - 160_000).toLong().coerceIn(1_000_000, 80_000_000)
        }

        fun fileName(p: Project): String {
            val base = p.name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().replace(' ', '-').ifEmpty { "clapchat" }
            return "$base.mp4"
        }
    }
}
