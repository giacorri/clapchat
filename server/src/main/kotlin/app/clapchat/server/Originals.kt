package app.clapchat.server

import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.OriginalsList
import app.clapchat.shared.api.ServerFolder
import app.clapchat.shared.api.ServerVideo
import app.clapchat.shared.model.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** The real path of [path], links resolved. What lies outside [Config.linkRoots] gets one answer, whether it exists or not. */
internal fun Config.allowed(path: String): Path {
    if (linkRoots.isEmpty()) throw ApiFailure(403, ApiError(ErrorCodes.BAD_REQUEST, "Using files where they are is off. Set CLAPCHAT_LINK_ROOTS on the server."))
    val asked = runCatching { Path.of(path) }.getOrNull()?.takeIf { it.isAbsolute }?.normalize() ?: throw badRequest("The path must be absolute")
    val real = runCatching { asked.toRealPath() }.getOrNull()
    if (real == null && linkRoots.any { asked.startsWith(it.toAbsolutePath().normalize()) })
        throw ApiFailure(404, ApiError(ErrorCodes.NOT_FOUND, "There is nothing at that path. If it is on an external disk, connect it."))
    if (real == null || !isAllowed(real))
        throw ApiFailure(403, ApiError(ErrorCodes.BAD_REQUEST, "That path is not in a folder the server may use files from (CLAPCHAT_LINK_ROOTS)."))
    return real
}

private fun Config.realRoots(): List<Path> = linkRoots.mapNotNull { runCatching { it.toRealPath() }.getOrNull() }
private fun Config.isAllowed(real: Path): Boolean = realRoots().any { real.startsWith(it) }

/** The videos in the folders of [Config.linkRoots], for the app to pick from. It only ever reads there. */
class Originals(private val config: Config, private val media: Media, private val cache: Path, private val answerMs: Long = 10_000) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probes = ConcurrentHashMap<String, Deferred<Probe?>>()
    /** An external disk reads one file at a time best; a few together hide the wait for each to answer. */
    private val probing = Semaphore(4)
    private val drawing = Semaphore(2)

    /** What is in the folder at [path]; null is the top: the allowed folders, or what is in the only one. */
    suspend fun list(path: String?): OriginalsList {
        // A disk that hangs blocks the thread that asks it: the thread is left behind, the app gets its answer.
        val list = withTimeoutOrNull(answerMs) { scope.async { read(path) }.await() } ?: throw silent()
        val read = list.videos.map(::probe)
        // What is still missing goes on being read, for when the app asks again.
        withTimeoutOrNull(PROBES_MS) { read.awaitAll() }
        return list.copy(videos = list.videos.zip(read) { v, probe -> v.with(probe) }.sortedWith(NEWEST_FIRST))
    }

    private fun read(path: String?): OriginalsList {
        if (path == null) {
            val roots = config.linkRoots.map { root ->
                val real = runCatching { root.toRealPath() }.getOrNull()?.takeIf { it.isDirectory() }
                ServerFolder((real ?: root.toAbsolutePath().normalize()).toString(), root.name.ifEmpty { root.toString() }, offline = real == null)
            }.distinctBy { it.path }
            return roots.singleOrNull()?.takeIf { !it.offline }?.let { read(it.path) } ?: OriginalsList(folders = roots)
        }
        val folder = config.allowed(path)
        if (!folder.isDirectory()) throw badRequest("That path is not a folder")
        val entries = try { folder.listDirectoryEntries() } catch (_: IOException) {
            throw ApiFailure(503, ApiError(ErrorCodes.NOT_FOUND, "The folder ${folder.name} could not be read. If it is on an external disk, check that it is connected."))
        }.filter { !it.name.startsWith(".") }
        // A link may lead out of the allowed folders: what it leads to decides, as it does when adding the file.
        val real = entries.mapNotNull { e -> runCatching { e.toRealPath() }.getOrNull()?.takeIf(config::isAllowed)?.let { e to it } }
        val light = entries.flatMap { e -> config.lightCopies.mapNotNull { it.beside(e) } }.toSet()
        return OriginalsList(
            folder = ServerFolder(folder.toString(), folder.name),
            parent = folder.parent?.takeIf { config.isAllowed(it) }?.toString() ?: "".takeIf { config.linkRoots.size > 1 },
            folders = real.filter { it.second.isDirectory() }.map { (e, r) -> ServerFolder(r.toString(), e.name) }.sortedBy { it.name.lowercase() },
            videos = real.filter { (e, r) -> e !in light && e.extension.lowercase() in VIDEO && r.isRegularFile() && Files.isReadable(r) }
                .mapNotNull { (e, r) -> runCatching { ServerVideo(r.toString(), e.name, r.fileSize(), date(r.getLastModifiedTime().toInstant())) }.getOrNull() },
        )
    }

    private fun date(at: Instant) = LocalDateTime.ofInstant(at, ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"))
    private fun key(v: ServerVideo) = "${v.path}|${v.size}|${v.date}"

    private fun probe(v: ServerVideo): Deferred<Probe?> {
        val key = key(v)
        return probes.computeIfAbsent(key) {
            scope.async {
                try { probing.withPermit { media.probe(Path.of(v.path)) } } catch (_: MediaTimeout) { probes.remove(key); null } catch (_: MediaException) { null }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun ServerVideo.with(probe: Deferred<Probe?>): ServerVideo {
        if (!probe.isCompleted) return this
        val p = runCatching { probe.getCompleted() }.getOrNull()?.takeIf { it.kind == MediaKind.Video } ?: return copy(readable = false)
        return copy(durationUs = p.durationUs, width = p.width, height = p.height, hasAudio = p.hasAudio,
            // The file's own date is when the recording ended, or when it was copied.
            date = p.shotAt?.let(::date) ?: date)
    }

    /** A small picture of the video at [path], drawn from its light copy when it has one: the original can be gigabytes of 4K. */
    suspend fun thumbnail(path: String): Path = withTimeoutOrNull(answerMs * 3) { scope.async { draw(path) }.await() } ?: throw silent()

    private suspend fun draw(path: String): Path {
        val file = config.allowed(path)
        if (!file.isRegularFile() || file.extension.lowercase() !in VIDEO) throw notFound("Video")
        val name = MessageDigest.getInstance("SHA-256").digest("$file|${file.fileSize()}|${file.getLastModifiedTime().toMillis()}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val picture = cache.createDirectories().resolve("$name.jpg")
        if (picture.exists()) return picture
        return drawing.withPermit {
            if (picture.exists()) return@withPermit picture
            val light = config.lightCopies.firstNotNullOfOrNull { it.beside(file) }
                ?.let { runCatching { it.toRealPath() }.getOrNull() }?.takeIf { it.parent == file.parent && Files.isReadable(it) }
            // Made aside, so a picture half written is never served.
            val temp = Files.createTempFile(cache, "new-", ".jpg")
            try {
                var last: MediaException? = null
                for (source in listOfNotNull(light, file)) try {
                    media.makeThumbnail(source, media.probe(source), temp)
                    if (temp.fileSize() > 0) return@withPermit Files.move(temp, picture, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: MediaException) { last = e }
                throw ApiFailure(404, ApiError(ErrorCodes.NOT_FOUND, last?.message ?: "This video has no picture to show"))
            } finally { Files.deleteIfExists(temp) }
        }
    }

    private fun silent() = ApiFailure(503, ApiError(ErrorCodes.NOT_FOUND, "The disk with the originals does not answer. Check that it is connected, then try again."))

    private companion object {
        const val PROBES_MS = 4_000L
        val NEWEST_FIRST = compareByDescending<ServerVideo> { it.date }.thenBy { it.name }
        val VIDEO = setOf("mp4", "mov", "m4v", "mkv", "webm", "avi", "mts", "m2ts", "3gp")
    }
}
