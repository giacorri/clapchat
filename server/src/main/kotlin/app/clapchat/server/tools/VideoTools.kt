package app.clapchat.server.tools

import app.clapchat.server.Machine
import app.clapchat.server.TimeStretch
import app.clapchat.shared.model.Retimed
import app.clapchat.shared.model.StabilizeLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What the tools need to know about a source beyond [app.clapchat.server.Probe]. */
data class StreamInfo(val fps: Double, val fpsText: String, val videoCodec: String?, val audioCodec: String?, val durationS: Double,
                      /** Colour description as ffprobe names it (space, primaries, transfer), null where the file says nothing. */
                      val colorSpace: String? = null, val colorPrimaries: String? = null, val colorTransfer: String? = null)

/** The motion file vid.stab writes as text: per frame, how far each measured field moved, in pixels. */
internal object VidstabMotion {
    /** How many times smaller a picture is measured. */
    fun reduction(shortSide: Int) = ((shortSide + MEASURED_SHORT_SIDE - 1) / MEASURED_SHORT_SIDE).coerceAtLeast(1)

    /** [motion] measured on a picture [times] smaller, for the full one: movement, place and size of every field. */
    fun enlarge(motion: String, times: Int): String {
        if (!motion.startsWith("VID.STAB")) throw ToolException("This ffmpeg's vid.stab cannot write the movement as text")
        return FIELD.replace(motion) { m -> "(LM " + m.groupValues.drop(1).joinToString(" ") { "${it.toInt() * times}" } }
    }

    private const val MEASURED_SHORT_SIDE = 1440
    private val FIELD = Regex("""\(LM (-?\d+) (-?\d+) (-?\d+) (-?\d+) (-?\d+)""")
}

/** ffmpeg recipes of the server tools. Times are seconds of source time. */
class VideoTools(private val config: ToolsConfig, private val proc: Proc, private val ffmpeg: String, private val ffprobe: String,
                 /** The most RIFE's pictures may take on the disk at a time. */
                 private val rifeDiskBytes: Long = 2_000_000_000) {

    suspend fun info(file: Path): StreamInfo {
        val out = proc.run(listOf(ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", file.toString()), 60).stdout
        val root = Json.parseToJsonElement(out).jsonObject
        val streams = root["streams"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val v = streams.firstOrNull { it.str("codec_type") == "video" }
        val a = streams.firstOrNull { it.str("codec_type") == "audio" }
        // r_frame_rate is the stream's base rate; phones writing variable frame rate report odd values there.
        val (fps, text) = listOfNotNull(v?.str("r_frame_rate"), v?.str("avg_frame_rate"))
            .map { it to rate(it) }.firstOrNull { it.second in 1.0..240.0 }?.let { it.second to it.first } ?: (30.0 to "30")
        val duration = root["format"]?.jsonObject?.str("duration")?.toDoubleOrNull() ?: 0.0
        return StreamInfo(fps, text, v?.str("codec_name"), a?.str("codec_name"), duration,
            v?.color("color_space"), v?.color("color_primaries"), v?.color("color_transfer"))
    }

    /** A filter that writes the source's colour description on raw frames, which carry none; the range is video's. */
    fun colorTags(info: StreamInfo): List<String> = listOf("-vf", "setparams=" + listOfNotNull("range=tv", info.colorSpace?.let { "colorspace=$it" },
        info.colorPrimaries?.let { "color_primaries=$it" }, info.colorTransfer?.let { "color_trc=$it" }).joinToString(":"))

    /** Encoder arguments for pictures the tools write. */
    fun videoCodec(): List<String> = if (config.encoder == "nvenc")
        listOf("-c:v", "h264_nvenc", "-preset", "p5", "-rc", "vbr", "-cq", "19", "-b:v", "0", "-pix_fmt", "yuv420p")
    else
        listOf("-c:v", "libx264", "-preset", "fast", "-crf", "18", "-pix_fmt", "yuv420p")

    private val aac = listOf("-c:a", "aac", "-b:a", "192k")

    /** Copy the sound when the MP4/MOV container takes it as is, else re-encode it to AAC. */
    private fun audioCopyOrAac(info: StreamInfo) = if (info.audioCodec in MP4_AUDIO) listOf("-c:a", "copy") else aac

    /** Reversed picture and sound of [startS, startS+lenS], in chunks so long or large clips fit in memory. */
    suspend fun reverse(src: Path, info: StreamInfo, w: Int, h: Int, hasAudio: Boolean, startS: Double, lenS: Double, work: Path, out: Path, progress: (Double) -> Unit) {
        // ffmpeg's reverse filter keeps every decoded frame in memory: ~0.5 GB per chunk.
        val frameBytes = w.toDouble() * h * 1.5
        val chunkS = (REVERSE_BUFFER_BYTES / (frameBytes * info.fps)).coerceIn(1.0, 10.0)
        val n = max(1, ceil(lenS / chunkS - 1e-6).toInt())
        val parts = (0 until n).map { k ->
            val from = k * chunkS
            val dur = min(chunkS, lenS - from)
            val part = work.resolve("rev_%04d.mp4".format(k))
            proc.run(listOf(ffmpeg, "-y", "-v", "error", "-nostats", "-ss", t(startS + from), "-t", t(dur), "-i", src.toString(),
                "-an", "-vf", "fps=${info.fpsText},reverse") + videoCodec() + listOf(part.toString()))
            progress((k + 1).toDouble() / (n + 1))
            part
        }
        val list = work.resolve("rev.txt").also { f -> f.writeText(parts.reversed().joinToString("\n") { "file '${it.name}'" }) }
        val audio = if (hasAudio) work.resolve("rev_audio.m4a").also { reverseSound(src, startS, lenS, work, it) } else null
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", list.toString()) +
            (audio?.let { listOf("-i", it.toString(), "-map", "0:v", "-map", "1:a", "-shortest") } ?: listOf("-map", "0:v")) +
            listOf("-c", "copy", "-movflags", "+faststart", out.toString()))
        progress(1.0)
    }

    /** ffmpeg's areverse keeps the whole sound in memory: here it is turned round on the disk, a piece at a time from the end. */
    private suspend fun reverseSound(src: Path, startS: Double, lenS: Double, work: Path, out: Path) {
        val raw = work.resolve("rev.pcm")
        val turned = work.resolve("rev_turned.pcm")
        val format = listOf("-f", "s16le", "-ar", "$SOUND_RATE", "-ac", "2")
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(startS), "-t", t(lenS), "-i", src.toString(), "-map", "0:a:0", "-vn") + format + raw.toString())
        runInterruptible(Dispatchers.IO) {
            FileChannel.open(raw, StandardOpenOption.READ).use { ch ->
                turned.outputStream().buffered(1 shl 16).use { o ->
                    val buffer = ByteBuffer.allocate(1 shl 20)
                    var end = ch.size() / STEREO_FRAME * STEREO_FRAME
                    while (end > 0) {
                        val from = max(0, end - buffer.capacity())
                        buffer.clear().limit((end - from).toInt())
                        while (buffer.hasRemaining() && ch.read(buffer, from + buffer.position()) >= 0) Unit
                        for (i in buffer.limit() - STEREO_FRAME downTo 0 step STEREO_FRAME) o.write(buffer.array(), i, STEREO_FRAME)
                        end = from
                    }
                }
            }
        }
        raw.deleteIfExists()
        proc.run(listOf(ffmpeg, "-y", "-v", "error") + format + listOf("-i", turned.toString()) + aac + out.toString())
        turned.deleteIfExists()
    }

    /**
     * [r] (its window of [src]) played along its speed curve into [out]: picture at [fps], a constant rate, and sound at its own pitch.
     * Each frame shows the source picture of its instant on the same [app.clapchat.shared.model.SpeedCurve.nodes] the preview follows.
     * One frame more than the length is written, so a renderer that counts frames never asks past the end. Returns the length in µs.
     */
    suspend fun retime(src: Path, r: Retimed, picture: Boolean, sound: Boolean, flatten: Boolean, fps: Int, work: Path, out: Path, progress: (Double) -> Unit): Long {
        val curve = requireNotNull(r.speedCurve)
        val frames = (r.durationUs / 1e6 * fps).roundToInt().coerceAtLeast(1) + 1
        val lengthS = frames.toDouble() / fps
        val wav = if (sound) work.resolve("curve.wav").also { retimeSound(src, r, lengthS, work, it) } else null
        progress(0.1)
        // Decoding starts a little early: the picture on screen at the first instant may have begun before it.
        val from = max(0.0, r.sourceInUs / 1e6 - 0.5)
        val nodes = curve.nodes
        val origin = curve.clockUs(r.sourceInUs.toDouble())
        // The curve as a sum, a term per straight piece; the first and the last go on for ever.
        val at = "(T+${t(from)})"
        val n = nodes.sourceUs.size
        val terms = buildList {
            add(t((nodes.clockUs[0] - origin) / 1e6))
            add("min($at-${t(nodes.sourceUs[0] / 1e6)},0)/${curve.points.first().speed}")
            for (k in 1 until n) {
                val span = (nodes.sourceUs[k] - nodes.sourceUs[k - 1]) / 1e6
                add("clip($at-${t(nodes.sourceUs[k - 1] / 1e6)},0,${t(span)})*${"%.8f".format(Locale.ROOT, (nodes.clockUs[k] - nodes.clockUs[k - 1]) / 1e6 / span)}")
            }
            add("max($at-${t(nodes.sourceUs[n - 1] / 1e6)},0)/${curve.points.last().speed}")
        }
        val alpha = if (flatten) "format=yuva444p,premultiply=inplace=1," else ""
        // round=up puts on each output frame the last source picture that had begun by then, as a player does.
        val vf = "${alpha}setpts='${sum(terms)}/TB',fps=$fps:start_time=0:round=up,tpad=stop=-1:stop_mode=clone,trim=end_frame=$frames"
        if (picture) encode(
            listOf("-ss", t(from), "-t", t(r.sourceOutUs / 1e6 - from), "-i", src.toString()) + (wav?.let { listOf("-i", it.toString()) } ?: emptyList()) +
                listOf("-map", "0:v:0") + (wav?.let { listOf("-map", "1:a:0") } ?: emptyList()) + listOf("-vf", vf) + videoCodec() + aac +
                listOf("-movflags", "+faststart", out.toString()), lengthS) { progress(0.1 + 0.9 * it) }
        else encode(listOf("-i", requireNotNull(wav).toString()) + aac + listOf("-movflags", "+faststart", out.toString()), lengthS) { progress(0.1 + 0.9 * it) }
        return (lengthS * 1e6).toLong()
    }

    /** Added up in pairs: ffmpeg 9 refuses expressions nested about 100 deep, and a flat `a+b+c…` nests once per term. */
    private fun sum(terms: List<String>): String =
        if (terms.size == 1) terms[0] else "(${sum(terms.take(terms.size / 2))}+${sum(terms.drop(terms.size / 2))})"

    private suspend fun retimeSound(src: Path, r: Retimed, lengthS: Double, work: Path, out: Path) {
        val raw = work.resolve("curve.pcm")
        val inS = r.sourceInUs / 1e6
        // A mono sound goes to both channels at full level, as the preview plays it.
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(inS), "-t", t(r.sourceDurationUs / 1e6), "-i", src.toString(), "-map", "0:a:0", "-vn",
            "-af", "aresample=$SOUND_RATE:async=1:first_pts=0," + if (channels(src) == 1) "pan=stereo|c0=c0|c1=c0" else "aformat=channel_layouts=stereo", "-f", "s16le", raw.toString()))
        runInterruptible(Dispatchers.IO) {
            FileChannel.open(raw, StandardOpenOption.READ).use { ch ->
                val frameBytes = 2 * TimeStretch.CHANNELS
                val inFrames = (ch.size() / frameBytes).toInt()
                val source = ch.map(FileChannel.MapMode.READ_ONLY, 0, inFrames.toLong() * frameBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val outFrames = (lengthS * SOUND_RATE).roundToInt()
                val curve = requireNotNull(r.speedCurve)
                val origin = curve.clockUs(r.sourceInUs.toDouble())
                DataOutputStream(out.outputStream().buffered(1 shl 16)).use { o ->
                    val bytes = ByteBuffer.allocate(1 shl 14).order(ByteOrder.LITTLE_ENDIAN)
                    o.write(wavHeader(outFrames.toLong() * frameBytes))
                    TimeStretch.stretch(source, inFrames, outFrames, { f -> (curve.sourceUs(origin + f * 1e6 / SOUND_RATE) - r.sourceInUs) * SOUND_RATE / 1e6 }) { block, n ->
                        if (Thread.interrupted()) throw InterruptedException()
                        bytes.clear()
                        for (i in 0 until n * TimeStretch.CHANNELS) bytes.putShort(block[i])
                        o.write(bytes.array(), 0, bytes.position())
                    }
                }
            }
        }
    }

    private suspend fun channels(src: Path): Int = proc.run(listOf(ffprobe, "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=channels", "-of", "csv=p=0", src.toString()), 60)
        .stdout.trim().lineSequence().firstOrNull()?.trim()?.trimEnd(',')?.toIntOrNull() ?: 0

    private fun wavHeader(dataBytes: Long): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        val frameBytes = 2 * TimeStretch.CHANNELS
        put("RIFF".toByteArray()); putInt((36 + dataBytes).toInt()); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(TimeStretch.CHANNELS.toShort()); putInt(SOUND_RATE); putInt(SOUND_RATE * frameBytes); putShort(frameBytes.toShort()); putShort(16)
        put("data".toByteArray()); putInt(dataBytes.toInt())
    }.array()

    /**
     * [startS, endS] of [src] as a file of its own, its picture and sound copied as they are. A copy can only start on a
     * keyframe: returns where in [src] the piece starts, at or before [startS]. [out] gives it its place, once that is known.
     */
    suspend fun copyWindow(src: Path, startS: Double, endS: Double, out: (Double) -> Path): Pair<Double, Path> {
        val from = keyframeBefore(src, startS)
        val file = out(from)
        if (file.exists()) return from to file
        val part = file.resolveSibling("part-${file.name}")
        try {
            proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(from), "-i", src.toString(), "-t", t(endS - from), "-map", "0:v:0?", "-map", "0:a:0?",
                "-c", "copy", "-movflags", "+faststart", part.toString()))
            // ffmpeg can end well on a file whose disk went away half way through.
            if (info(part).durationS < endS - from - 0.5) throw ToolException("Could not read this part of the original")
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { part.deleteIfExists() }
        return from to file
    }

    private suspend fun keyframeBefore(src: Path, atS: Double): Double {
        if (atS <= 0) return 0.0
        fun query(interval: List<String>, entries: String) = listOf(ffprobe, "-v", "error", "-select_streams", "v:0") + interval +
            listOf("-show_entries", entries, "-print_format", "json", src.toString())
        // ffprobe reads the file's own clock, ffmpeg's -ss counts from the file's start.
        val begin = Json.parseToJsonElement(proc.run(query(emptyList(), "format=start_time"), 60).stdout).jsonObject["format"]?.jsonObject?.str("start_time")?.toDoubleOrNull() ?: 0.0
        val packet = Json.parseToJsonElement(proc.run(query(listOf("-read_intervals", "${t(atS + begin)}%+#1"), "packet=pts_time"), 60).stdout)
            .jsonObject["packets"]?.jsonArray?.firstOrNull()?.jsonObject ?: return atS
        return ((packet.str("pts_time")?.toDoubleOrNull() ?: 0.0) - begin).coerceIn(0.0, atS)
    }

    /** The whole file mirrored left-right ("hflip") or upside down ("vflip"); the sound is copied. */
    suspend fun flip(src: Path, info: StreamInfo, filter: String, out: Path, progress: (Double) -> Unit) {
        encode(listOf("-i", src.toString(), "-map", "0:v:0", "-map", "0:a:0?", "-vf", filter) + videoCodec() + audioCopyOrAac(info) +
            listOf("-movflags", "+faststart", out.toString()), info.durationS, progress)
    }

    suspend fun flipImage(src: Path, filter: String, out: Path) {
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-i", src.toString(), "-vf", filter, "-frames:v", "1", "-q:v", "2", out.toString()))
    }

    /** One frame at [atS] as a JPEG. */
    suspend fun still(src: Path, info: StreamInfo, atS: Double, out: Path) {
        val at = atS.coerceIn(0.0, max(0.0, info.durationS - 2.0 / info.fps))
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(at), "-i", src.toString(), "-frames:v", "1", "-q:v", "2", out.toString()))
        if (!out.exists() || out.fileSize() == 0L) {
            // Seeking past the last decodable frame gives nothing: take the last one instead.
            proc.run(listOf(ffmpeg, "-y", "-v", "error", "-sseof", "-1", "-i", src.toString(), "-update", "1", "-q:v", "2", out.toString()))
        }
        if (!out.exists() || out.fileSize() == 0L) throw ToolException("Could not take a picture from this clip")
    }

    /**
     * Cleaner sound: rumble cut, steady background noise taken down by [DENOISE_DB] (and RNNoise when
     * configured); the picture is copied. The noise level is measured in the file's quietest moments.
     */
    suspend fun denoise(src: Path, info: StreamInfo, out: Path, progress: (Double) -> Unit) {
        val floor = noiseFloorDb(src)
        progress(0.15)
        val filters = listOfNotNull(
            "highpass=f=80",
            config.rnnoiseModel?.let { "arnndn=m='${it.replace("'", "\\'")}':mix=0.9" },
            // afftdn leaves alone what is louder than its noise floor (nf), so the floor has to be the real one.
            "afftdn=nr=$DENOISE_DB:nf=${"%.1f".format(Locale.ROOT, floor)}",
        ).joinToString(",")
        val step: (Double) -> Unit = { progress(0.15 + 0.85 * it) }
        val common = listOf("-i", src.toString(), "-map", "0:v:0?", "-map", "0:a:0", "-af", filters) + aac + listOf("-movflags", "+faststart")
        try {
            encode(common + listOf("-c:v", "copy", out.toString()), info.durationS, step)
        } catch (e: ToolException) {
            // A picture codec the container refuses to copy: re-encode it instead.
            encode(common + videoCodec() + listOf(out.toString()), info.durationS, step)
        }
    }

    /** Loudness of the background: the 10th percentile of the sound level over 0.1 s windows, in dBFS. */
    suspend fun noiseFloorDb(src: Path): Double {
        val out = proc.run(listOf(ffmpeg, "-v", "error", "-i", src.toString(), "-vn", "-af",
            "aresample=48000,asetnsamples=n=4800:p=0,astats=metadata=1:reset=1:measure_perchannel=none," +
                "ametadata=print:key=lavfi.astats.Overall.RMS_level:file=-", "-f", "null", "-")).stdout
        val levels = out.lineSequence().mapNotNull { it.substringAfter("RMS_level=", "").toDoubleOrNull() }
            .filter { it.isFinite() && it > -120 }.sorted().toList()
        if (levels.isEmpty()) return -60.0
        return (levels[levels.size / 10] + 1).coerceIn(-80.0, -20.0)
    }

    /**
     * [startS, startS+lenS] played [factor] times slower at the source frame rate, the new frames made
     * by motion interpolation (RIFE when configured, else ffmpeg's minterpolate split over [ToolsConfig.threads]
     * workers), the sound slowed without changing its pitch.
     */
    suspend fun slowMotion(src: Path, info: StreamInfo, w: Int, h: Int, hasAudio: Boolean, startS: Double, lenS: Double, factor: Int, work: Path, out: Path, progress: (Double) -> Unit) {
        val video = work.resolve("slow_video.mp4")
        if (config.rifeBin != null) rife(src, info, w, h, startS, lenS, factor, work, video, progress)
        else minterpolate(src, info, w, h, startS, lenS, factor, work, video, progress)
        val audio = if (hasAudio) work.resolve("slow_audio.m4a").also {
            val tempo = List(if (factor == 4) 2 else 1) { "atempo=0.5" }.joinToString(",")
            proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(startS), "-t", t(lenS), "-i", src.toString(), "-vn", "-af", tempo) + aac + listOf(it.toString()))
        } else null
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-i", video.toString()) +
            (audio?.let { listOf("-i", it.toString(), "-map", "0:v", "-map", "1:a") } ?: listOf("-map", "0:v")) +
            listOf("-c", "copy", "-movflags", "+faststart", out.toString()))
        progress(1.0)
    }

    private suspend fun minterpolate(src: Path, info: StreamInfo, w: Int, h: Int, startS: Double, lenS: Double, factor: Int, work: Path, out: Path, progress: (Double) -> Unit) {
        val frames = max(1, (lenS * info.fps).roundToInt())
        // minterpolate runs on one core: split the window into pieces done side by side, as many at once
        // as memory allows (each holds ~0.5 KB per pixel: 1 GB at 1080p).
        val pieces = min(config.threads, max(1, frames / MIN_PIECE_FRAMES))
        val bounds = (0..pieces).map { it * frames / pieces }
        val done = DoubleArray(pieces)
        val perWorker = w.toLong() * h * MINTERPOLATE_BYTES_PER_PIXEL
        val gate = Semaphore(min(pieces, max(1, (Machine.availableMemory() / 2 / perWorker).toInt())))
        val parts = coroutineScope {
            (0 until pieces).map { k ->
                async {
                    gate.withPermit {
                        val first = bounds[k]
                        val count = bounds[k + 1] - first
                        val part = work.resolve("slow_%04d.mp4".format(k))
                        // One extra frame (or a held copy at the very end) so the in-betweens reach the next piece.
                        val vf = "fps=${info.fpsText},trim=end_frame=${count + 1},tpad=stop_mode=clone:stop=1," +
                            "setpts=$factor*(PTS-STARTPTS),minterpolate=fps=${info.fpsText}:mi_mode=mci:mc_mode=aobmc:me_mode=bidir:vsbmc=1," +
                            "trim=end_frame=${count * factor}"
                        encode(listOf("-ss", t(startS + first / info.fps), "-t", t((count + 2) / info.fps), "-i", src.toString(), "-an", "-vf", vf) + videoCodec() +
                            listOf("-r", info.fpsText, part.toString()), count * factor / info.fps) { f ->
                            synchronized(done) { done[k] = f; progress(0.95 * done.sum() / pieces) }
                        }
                        part
                    }
                }
            }.awaitAll()
        }
        concat(parts, work, out)
    }

    private suspend fun rife(src: Path, info: StreamInfo, w: Int, h: Int, startS: Double, lenS: Double, factor: Int, work: Path, out: Path, progress: (Double) -> Unit) {
        val bin = config.rifeBin!!
        val model = config.rifeModel ?: Path.of(bin).toAbsolutePath().parent.resolve("rife-v4.6").toString()
        // Its pictures are PNG files, some 20 MB each on a large camera: a piece at a time, the disk holds only one piece's.
        val piece = rifePiece(w, h, factor)
        val total = max(1, (lenS * info.fps).roundToInt())
        val parts = mutableListOf<Path>()
        var first = 0
        while (first < total) {
            // A single frame left over goes with the piece before: there is nothing to put between it and itself.
            val last = if (total - first - piece < 2) total else first + piece
            val input = work.resolve("rife_in").createDirectories()
            val output = work.resolve("rife_out").createDirectories()
            // One frame more than the piece, for the in-betweens that lead to the next one.
            proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(startS + first / info.fps), "-t", t(min(lenS - first / info.fps, (last - first + 2) / info.fps)), "-i", src.toString(), "-an",
                "-vf", "fps=${info.fpsText}", "-frames:v", "${last - first + 1}", "-q:v", "2", input.resolve("%08d.jpg").toString()))
            val count = input.listDirectoryEntries("*.jpg").size
            if (count < 2) { if (parts.isEmpty()) throw ToolException("This clip is too short to slow down"); break }
            proc.run(listOf(bin, "-i", input.toString(), "-o", output.toString(), "-n", (count * factor).toString(), "-m", model, "-f", "%08d.png") +
                (config.rifeGpu?.let { listOf("-g", it) } ?: emptyList()), failure = "Frame interpolation (RIFE) failed. Check the server log.")
            parts.add(work.resolve("slow_%04d.mp4".format(parts.size)).also {
                proc.run(listOf(ffmpeg, "-y", "-v", "error", "-framerate", info.fpsText, "-i", output.resolve("%08d.png").toString()) + videoCodec() +
                    listOf("-frames:v", "${(if (last < total) min(count, last - first) else count) * factor}", "-r", info.fpsText, it.toString()))
            })
            input.toFile().deleteRecursively()
            output.toFile().deleteRecursively()
            first = last
            progress(0.95 * first / total)
        }
        concat(parts, work, out)
    }

    /** Frames of the source RIFE gets at a time: what keeps its pictures under [rifeDiskBytes], and enough to be worth starting it. */
    private fun rifePiece(w: Int, h: Int, factor: Int): Int =
        (rifeDiskBytes / (w.toLong() * h * RIFE_BYTES_PER_PIXEL * factor)).toInt().coerceAtLeast(RIFE_MIN_FRAMES)

    /** The most the pictures of one RIFE piece take on the disk. */
    fun rifeBytes(w: Int, h: Int, factor: Int): Long = (rifePiece(w, h, factor) + 1) * factor * w.toLong() * h * RIFE_BYTES_PER_PIXEL

    private suspend fun concat(parts: List<Path>, work: Path, out: Path) {
        val list = work.resolve("${out.name}.txt").also { f -> f.writeText(parts.joinToString("\n") { "file '${it.name}'" }) }
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", list.toString(), "-c", "copy", out.toString()))
    }

    /** True when [ffmpegBin] has vid.stab's two filters. */
    suspend fun hasVidstab(ffmpegBin: String): Boolean = runCatching {
        val out = proc.run(listOf(ffmpegBin, "-hide_banner", "-filters"), 30).stdout
        "vidstabdetect" in out && "vidstabtransform" in out
    }.getOrDefault(false)

    /**
     * [startS, startS+lenS] with the camera's shake taken out by vid.stab: the first pass measures how each frame moved,
     * the second moves it back along a smoothed path and zooms in just enough to hide the edges. [level] sets how much
     * shake is looked for and how long a stretch the path is smoothed over. The sound is kept.
     */
    suspend fun stabilize(ffmpegBin: String, src: Path, info: StreamInfo, shortSide: Int, hasAudio: Boolean, startS: Double, lenS: Double, level: StabilizeLevel,
                          work: Path, out: Path, progress: (Double) -> Unit) {
        val (shakiness, smoothing) = VIDSTAB.getValue(level)
        val trf = work.resolve("motion.trf")
        val window = listOf("-ss", t(startS), "-t", t(lenS), "-i", src.toString())
        // vid.stab reads the motion file by name inside a filter graph, where ':' separates options: escape it.
        val trfArg = trf.toString().replace("\\", "/").replace(":", "\\:")
        // Measuring costs about the square of the pixels: minutes a second on an 11 megapixel camera. Measured on a smaller
        // picture and brought back to size, the shake left is the same within a tenth of a pixel.
        val smaller = VidstabMotion.reduction(shortSide)
        val detect = "vidstabdetect=shakiness=$shakiness:accuracy=15:stepsize=6:result=$trfArg"
        // Older ffmpeg builds have no such option and always write text.
        val asText = if (smaller > 1 && "fileformat" in proc.run(listOf(ffmpegBin, "-hide_banner", "-h", "filter=vidstabdetect"), 30).stdout) ":fileformat=ascii" else ""
        encodeWith(ffmpegBin, window + listOf("-an", "-vf", if (smaller == 1) detect else "scale=iw/$smaller:ih/$smaller:flags=area,$detect$asText", "-f", "null", "-"), lenS) {
            progress(0.45 * it)
        }
        if (!trf.exists()) throw ToolException("Could not measure the camera's movement in this clip")
        if (smaller > 1) trf.writeText(VidstabMotion.enlarge(trf.readText(), smaller))
        encodeWith(ffmpegBin, window + listOf("-map", "0:v:0") + (if (hasAudio) listOf("-map", "0:a:0") else emptyList()) +
            listOf("-vf", "vidstabtransform=input=$trfArg:smoothing=$smoothing:optzoom=1:zoomspeed=0.25:interpol=bicubic,unsharp=5:5:0.6:3:3:0.3",
                "-r", info.fpsText) + videoCodec() + (if (hasAudio) aac else emptyList()) + listOf("-movflags", "+faststart", out.toString()), lenS) {
            progress(0.45 + 0.55 * it)
        }
    }

    /** Silences in [startS, startS+lenS] quieter than [thresholdDb] for at least [minS]. */
    suspend fun silences(src: Path, startS: Double, lenS: Double, thresholdDb: Double, minS: Double): List<Pair<Double, Double>> {
        val res = proc.run(listOf(ffmpeg, "-hide_banner", "-nostats", "-ss", t(startS), "-t", t(lenS), "-i", src.toString(), "-vn",
            "-af", "silencedetect=n=${"%.1f".format(Locale.ROOT, thresholdDb)}dB:d=${"%.2f".format(Locale.ROOT, minS)}", "-f", "null", "-"))
        return ToolMath.parseSilences(res.stderr, lenS)
    }

    /** [startS, startS+lenS] as 16 kHz mono WAV for speech recognition. */
    suspend fun speechAudio(src: Path, startS: Double, lenS: Double, out: Path) {
        proc.run(listOf(ffmpeg, "-y", "-v", "error", "-ss", t(startS), "-t", t(lenS), "-i", src.toString(), "-vn",
            "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", out.toString()))
    }

    /** Runs ffmpeg with [args], reporting progress against [expectedS] of output. */
    private suspend fun encode(args: List<String>, expectedS: Double, progress: (Double) -> Unit) = encodeWith(ffmpeg, args, expectedS, progress)

    private suspend fun encodeWith(ffmpegBin: String, args: List<String>, expectedS: Double, progress: (Double) -> Unit) {
        proc.run(listOf(ffmpegBin, "-y", "-v", "error", "-nostats", "-progress", "pipe:1") + args, onStdout = { line ->
            if (line.startsWith("out_time_us=") && expectedS > 0) line.substringAfter('=').toLongOrNull()?.let { progress((it / 1e6 / expectedS).coerceIn(0.0, 1.0)) }
        })
    }

    private fun JsonObject.color(k: String) = str(k)?.takeIf { it != "unknown" && it != "reserved" }
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun rate(s: String): Double {
        val p = s.split('/').map { it.toDoubleOrNull() ?: 0.0 }
        return if (p.size == 2) (if (p[1] == 0.0) 0.0 else p[0] / p[1]) else p[0]
    }
    private fun t(s: Double) = "%.6f".format(Locale.ROOT, s)

    companion object {
        private const val SOUND_RATE = 48_000
        private const val REVERSE_BUFFER_BYTES = 512.0 * 1024 * 1024
        private const val MIN_PIECE_FRAMES = 20
        private const val MINTERPOLATE_BYTES_PER_PIXEL = 600L
        private const val DENOISE_DB = 18
        private const val STEREO_FRAME = 4
        private const val RIFE_BYTES_PER_PIXEL = 2L
        private const val RIFE_MIN_FRAMES = 12
        private val MP4_AUDIO = setOf("aac", "mp3", "ac3", "eac3", "alac", "opus")
        /** vid.stab's shakiness (1-10: how much movement to look for) and smoothing (frames each way) per level. */
        val VIDSTAB = mapOf(
            StabilizeLevel.Light to (4 to 10),
            StabilizeLevel.Medium to (6 to 22),
            StabilizeLevel.Strong to (9 to 45),
        )
    }
}
