package app.clapchat.server.backend

import app.clapchat.server.Advance
import app.clapchat.server.Machine
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.TimelineOps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** Keeps the configured backend's capabilities and draws with FFmpeg, several times faster, the edits it draws the same. */
class FfmpegBackend(
    private val fallback: EditingBackend,
    private val ffmpeg: String,
    private val ffprobe: String,
    private val enabled: Boolean = true,
    /** A render is given up when nothing of it has moved for this long. */
    private val stallMs: Long = 600_000,
    private val freeMemory: () -> Long = Machine::availableMemory,
) : EditingBackend by fallback {
    private val log = LoggerFactory.getLogger(FfmpegBackend::class.java)

    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult {
        val excluded = if (enabled) whyNotFast(request) else "Disabled by configuration"
        currentCoroutineContext().ensureActive()
        if (excluded == null) {
            try {
                return renderFast(request, progress)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // The other renderer writes to the same disk.
                if (Machine.saysDiskFull(e.message)) throw BackendException(ErrorCodes.NO_SPACE, Machine.DISK_FULL)
                log.warn("Fast export skipped: {}", e.message.orEmpty().lineSequence().first().take(500))
            }
        } else {
            log.debug("Fast export skipped: {}", excluded)
        }
        val result = fallback.render(request, progress)
        log.info("Export rendered with {}", fallback.kind)
        return result
    }

    /** Only FFmpeg, whose failures come out as they are. */
    internal suspend fun renderFast(request: RenderRequest, progress: suspend (RenderProgress) -> Unit = {}): RenderResult =
        withContext(Dispatchers.IO) {
            val output = request.output.toAbsolutePath()
            val temp = Files.createTempDirectory(output.parent, ".ffmpeg-export-")
            val partial = temp.resolve("video.mp4")
            try {
                val sources = probeSources(request, temp.resolve("stderr"))
                val graph = { FastGraph(request, temp, sources) }
                val whole = graph()
                val first = whole.part(0, memory())
                progress(RenderProgress(0.18, "Rendering with FFmpeg"))
                val count = frameCounter(whole.length, progress)
                val rendered = if (first.end == whole.length) renderWhole(request, whole.build(), partial, temp, count)
                    else renderInParts(request, graph, first, partial, temp, count)
                check(rendered == whole.length) { "FFmpeg rendered $rendered of ${whole.length} frames" }
                currentCoroutineContext().ensureActive()
                Files.move(partial, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                log.info("Export rendered with FFmpeg")
                RenderResult()
            } finally {
                temp.toFile().deleteRecursively()
            }
        }

    /** A quarter of what is free: opening more clips at once is no faster, and the rest of the machine goes on working. */
    private fun memory(): Long = freeMemory() / 4

    private suspend fun renderWhole(request: RenderRequest, plan: FastExportPlan, output: Path, temp: Path, count: suspend (InputStream, Advance) -> Long): Long =
        run(command(plan) + PICTURE + rate(request) + encoding(request, plan) + output.toString(), temp.resolve("stderr")) { ffmpeg, advance -> count(ffmpeg.inputStream, advance) }

    /**
     * The same video drawn a few clips at a time, as many as the memory free at that moment opens. The parts go as plain
     * pictures through one encoder, which cannot tell: the file is the one [renderWhole] would write, with nothing to join.
     */
    private suspend fun renderInParts(request: RenderRequest, graph: () -> FastGraph, first: FastPart, output: Path, temp: Path,
                                      count: suspend (InputStream, Advance) -> Long): Long {
        val (width, height) = request.project.format.size(request.shortSide)
        val whole = graph()
        val sound = graph().sound(others = 1)
        val tags = "[0:v]setsar=1,setparams=range=tv:color_primaries=bt709:color_trc=bt709:colorspace=bt709[v]"
        val raw = listOf("-f", "rawvideo", "-pix_fmt", "yuv420p")
        val encoder = command(sound.copy(graph = listOf(tags, sound.graph).filter { it.isNotEmpty() }.joinToString(";\n")), soundOnly = true,
            before = raw + listOf("-video_size", "${width}x$height", "-framerate", request.fps.toString(), "-i", "pipe:0"))
        return run(encoder + PICTURE + rate(request) + encoding(request, sound) + output.toString(), temp.resolve("stderr")) { encoding, advance ->
            coroutineScope {
                val frames = async(Dispatchers.IO) { count(encoding.inputStream, advance) }
                var parts = 0
                encoding.outputStream.use { pictures ->
                    var part: FastPart? = first
                    while (part != null) {
                        val plan = graph().picture(part)
                        log.debug("Part {}: clips {} to {}", ++parts, part.first, part.last)
                        val bytes = run(command(plan) + PICTURE + rate(request) + raw + "pipe:1", temp.resolve("stderr-part")) { drawing, drawn ->
                            copy(drawing.inputStream, pictures, drawn)
                        }
                        check(bytes == plan.frames * width * height * 3 / 2) { "FFmpeg drew $bytes bytes for ${plan.frames} frames of ${width}x$height" }
                        part = if (part.end == whole.length) null else whole.part(part.last + 1, memory())
                    }
                }
                log.info("Export drawn in {} parts", parts)
                frames.await()
            }
        }
    }

    private fun copy(from: InputStream, to: OutputStream, advance: Advance): Long {
        val buffer = ByteArray(1 shl 20)
        var total = 0L
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return total
            to.write(buffer, 0, n)
            total += n
            advance.report("bytes", total.toString())
        }
    }

    /** Reads FFmpeg's reports to the end and says how many frames it wrote. */
    private fun frameCounter(total: Long, progress: suspend (RenderProgress) -> Unit): suspend (InputStream, Advance) -> Long = { reports, advance ->
        var count = 0L
        var reported = 0.18
        reports.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                advance.line(line)
                if (!line.startsWith("frame=")) continue
                count = line.substringAfter('=').trim().toLongOrNull() ?: continue
                val fraction = 0.18 + 0.76 * (count.toDouble() / total).coerceIn(0.0, 1.0)
                if (fraction > reported) {
                    progress(RenderProgress(fraction, "Rendering with FFmpeg"))
                    reported = fraction
                }
            }
        }
        count
    }

    /** FFmpeg up to its graph; [before] are inputs that come ahead of the plan's. */
    private fun command(plan: FastExportPlan, soundOnly: Boolean = false, before: List<String> = emptyList()): List<String> = buildList {
        addAll(listOf(ffmpeg, "-nostdin", "-v", "error", "-xerror", "-filter_complex_threads", "1"))
        addAll(before)
        for (input in plan.inputs) {
            if (soundOnly) add("-vn")
            else if (input.still) addAll(listOf("-loop", "1", "-framerate", plan.fps.toString()))
            // Decodes large HEVC several times faster; ffmpeg goes on in software where it cannot.
            else if (onMac) addAll(listOf("-hwaccel", "videotoolbox"))
            if (input.seekS > 0) addAll(listOf("-ss", input.seekS.toString()))
            addAll(listOf("-threads", "2", "-i", input.path.toString()))
        }
        addAll(listOf("-filter_complex", plan.graph))
    }

    private fun rate(request: RenderRequest) = listOf("-fps_mode", "cfr", "-r", request.fps.toString())

    private fun encoding(request: RenderRequest, plan: FastExportPlan): List<String> = buildList {
        addAll(listOf("-progress", "pipe:1", "-nostats"))
        if (plan.hasAudio) addAll(listOf("-map", "[a]", "-c:a", "aac", "-b:a", "320k", "-ar", FastGraph.AUDIO_RATE.toString(), "-ac", "2"))
        addAll(listOf("-c:v", "libx264", "-pix_fmt", "yuv420p", "-threads", "4", "-preset", "veryfast"))
        val bitrate = request.videoBitrate?.coerceIn(1_000_000, 80_000_000)
        addAll(if (bitrate == null) listOf("-crf", "18") else listOf("-b:v", bitrate.toString()))
        addAll(listOf("-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
            "-map_metadata", "-1", "-map_chapters", "-1", "-movflags", "+faststart"))
    }

    private val onMac = System.getProperty("os.name").startsWith("Mac")

    internal suspend fun probeSources(request: RenderRequest, diagnostics: Path): Map<Path, FastSource> = buildMap {
        val original = TimelineOps.clips(request.project).map { request.assets.getValue(it.assetId) } +
            request.sounds().filter { it.volume > 0 }.map(request::soundAsset)
        for (asset in original.distinctBy { it.original.toAbsolutePath() }) {
            check(withTimeoutOrNull<Unit>(PROBE_TIMEOUT_MS) {
                val source = checkSource(asset, diagnostics)
                if (source != null) put(asset.original.toAbsolutePath(), source)
            } != null) { "Source probe timed out" }
        }
    }

    private suspend fun checkSource(asset: RenderAsset, diagnostics: Path): FastSource? {
        val metadata = run(listOf(ffprobe, "-v", "error", "-threads", "1", "-show_streams", "-of", "json",
            asset.original.toAbsolutePath().toString()), diagnostics) { p, _ -> p.inputStream.bufferedReader().readText() }
        val source = Json.parseToJsonElement(metadata).jsonObject
        val streams = source.getValue("streams").jsonArray.map { it.jsonObject }
        if (asset.asset.kind == MediaKind.Audio) {
            check(streams.any { it["codec_type"]?.jsonPrimitive?.contentOrNull == "audio" }) { "Expected an audio stream" }
            return null
        }
        val video = streams.singleOrNull { it["codec_type"]?.jsonPrimitive?.contentOrNull == "video" }
            ?: error("Expected one video stream")
        fun field(key: String) = video[key]?.jsonPrimitive?.contentOrNull
        val still = asset.asset.kind == MediaKind.Image
        val rotation = sourceRotation(video)
        val w = field("width")?.toIntOrNull()
        val h = field("height")?.toIntOrNull()
        val (displayW, displayH) = if (rotation.swapsDimensions) h to w else w to h
        check(displayW == asset.asset.width && displayH == asset.asset.height &&
            field("sample_aspect_ratio") in setOf(null, "N/A", "0:1", "1:1")) {
            "Source display dimensions or sample aspect ratio do not match"
        }
        check(field("color_transfer") in setOf(null, "unknown", "bt709", "smpte170m", "iec61966-2-1") &&
            field("color_primaries") in setOf(null, "unknown", "bt709", "smpte170m", "bt470bg") &&
            (if (still) field("pix_fmt") in setOf("rgb24", "gray", "yuvj420p", "yuvj422p", "yuvj444p", "yuv420p")
            else field("pix_fmt") in setOf("yuv420p", "yuvj420p") && field("field_order") in setOf(null, "unknown", "progressive"))
        ) { "HDR, alpha, interlacing or unsupported source colour format" }
        if (still && field("codec_name") == "mjpeg") {
            val frames = run(listOf(ffprobe, "-v", "error", "-threads", "1", "-select_streams", "v:0", "-read_intervals", "%+#1",
                "-show_entries", "frame_side_data", "-of", "json", asset.original.toAbsolutePath().toString()), diagnostics) { p, _ -> p.inputStream.bufferedReader().readText() }
            val sides = Json.parseToJsonElement(frames).jsonObject["frames"]?.jsonArray.orEmpty()
            check(sides.none { frame -> frame.jsonObject["side_data_list"]?.jsonArray.orEmpty().any {
                it.jsonObject.containsKey("displaymatrix") || it.jsonObject.containsKey("rotation")
            } }) { "Photo has orientation metadata" }
        }
        val pixelFormat = field("pix_fmt").orEmpty()
        val matrix = if (pixelFormat == "rgb24" || pixelFormat == "gray") null else when (field("color_space")) {
            "bt709" -> "bt709"
            "smpte170m", "bt470bg" -> "bt601"
            null, "unknown" -> if (still || asset.asset.height < 720) "bt601" else "bt709"
            else -> error("Unsupported source colour matrix")
        }
        val range = if (matrix != null && (field("color_range") == "pc" || pixelFormat.startsWith("yuvj"))) "pc" else "tv"
        return FastSource(matrix, range)
    }

    private suspend fun <T> run(command: List<String>, diagnostics: Path, read: suspend (Process, Advance) -> T): T = coroutineScope {
        val process = ProcessBuilder(command).redirectError(diagnostics.toFile()).start()
        val advance = Advance(stallMs, process.toHandle())
        var stuck = false
        // Reading blocks until the process ends, so a stop is told to the process.
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (!advance.stalled()) delay(CHECK_MS)
                stuck = true
            } finally { process.destroyForcibly() }
        }
        val name = Path.of(command.first()).fileName
        fun said() = Files.newBufferedReader(diagnostics).use { it.readText() }.let { all -> all.lines().firstOrNull(Machine::saysDiskFull) ?: all.lineSequence().first() }.take(500)
        try {
            val output = runCatching { withContext(Dispatchers.IO) { read(process, advance) } }
            // Writing to a process that gave up fails too, but its own words say why.
            output.exceptionOrNull()?.let { if (it !is IOException || !process.waitFor(5, TimeUnit.SECONDS)) throw it }
            val exit = process.onExit().await().exitValue()
            check(!stuck) { "$name was stopped: nothing had moved for ${Advance.minutes(stallMs)}" }
            check(exit == 0) { "$name exited with code $exit: ${said()}" }
            output.getOrThrow()
        } finally {
            withContext(NonCancellable) {
                watch.cancelAndJoin()
                // Gone before its folder is deleted and the caller goes on.
                withTimeoutOrNull(5_000) { process.onExit().await() }
            }
        }
    }

    private companion object {
        val PICTURE = listOf("-map", "[v]")
        const val CHECK_MS = 2_000L
        const val PROBE_TIMEOUT_MS = 60_000L
    }
}

internal fun sourceRotation(video: JsonObject): SourceRotation {
    val display = video["side_data_list"]?.jsonArray.orEmpty().map { it.jsonObject }
    val matrices = display.filter { it["side_data_type"]?.jsonPrimitive?.contentOrNull == "Display Matrix" }
    check(matrices.size <= 1) { "Ambiguous source display matrix" }
    val matrix = matrices.singleOrNull()
    if (matrix != null) {
        val entries = matrix["displaymatrix"]?.jsonPrimitive?.contentOrNull.orEmpty().lineSequence()
            .filter { ':' in it }.flatMap { it.substringAfter(':').trim().split(Regex("\\s+")).asSequence() }
            .map { it.toLongOrNull() }.toList()
        check(entries.size == 9 && entries.all { it != null } && entries[2] == 0L && entries[5] == 0L &&
            entries[8] == 1_073_741_824L) { "Unsupported source display matrix" }
        val unit = 65_536L
        // The rotation tag alone cannot distinguish a quarter turn from a reflected image.
        // Transpose re-origins the result to its own bounding box, so affine translation is immaterial.
        return when (listOf(entries[0], entries[1], entries[3], entries[4])) {
            listOf(unit, 0L, 0L, unit) -> SourceRotation.None
            listOf(0L, unit, -unit, 0L) -> SourceRotation.Clockwise
            listOf(-unit, 0L, 0L, -unit) -> SourceRotation.HalfTurn
            listOf(0L, -unit, unit, 0L) -> SourceRotation.Counterclockwise
            else -> error("Source display matrix is mirrored or is not a quarter turn")
        }
    }
    val legacy = video["tags"]?.jsonObject?.get("rotate")?.jsonPrimitive?.contentOrNull ?: return SourceRotation.None
    return when (legacy.toIntOrNull()?.let { Math.floorMod(it, 360) }) {
        0 -> SourceRotation.None
        90 -> SourceRotation.Counterclockwise
        180 -> SourceRotation.HalfTurn
        270 -> SourceRotation.Clockwise
        else -> error("Source rotation is not a quarter turn")
    }
}
