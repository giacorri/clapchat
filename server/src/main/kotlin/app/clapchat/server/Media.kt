package app.clapchat.server

import app.clapchat.shared.api.Waveform
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/** [alpha]: a still picture with transparency (a sticker), whose previews keep it. */
data class Probe(val kind: MediaKind, val durationUs: Long, val width: Int, val height: Int, val hasAudio: Boolean, val alpha: Boolean = false)

class MediaException(message: String) : Exception(message)

/** ffprobe/ffmpeg wrappers: probing, preview proxies, thumbnails and filmstrips. */
class Media(private val config: Config) {
    private val log = LoggerFactory.getLogger(Media::class.java)

    suspend fun probe(file: Path): Probe = withContext(Dispatchers.IO) {
        val out = run(listOf(config.ffprobe, "-v", "error", "-print_format", "json", "-show_format", "-show_streams", file.toString()), timeoutS = 60)
        val root = Json.parseToJsonElement(out).jsonObject
        val streams = root["streams"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val video = streams.firstOrNull { it.str("codec_type") == "video" && it["disposition"]?.jsonObject?.get("attached_pic")?.jsonPrimitive?.intOrNull != 1 }
        val audio = streams.any { it.str("codec_type") == "audio" }
        val duration = root["format"]?.jsonObject?.str("duration")?.toDoubleOrNull()
            ?: video?.str("duration")?.toDoubleOrNull() ?: 0.0
        val format = root["format"]?.jsonObject?.str("format_name") ?: ""
        // Still images come through the image2 demuxer or an *_pipe one; a camera's MJPEG video does not.
        val isImage = video != null && !audio && (format == "image2" || format.endsWith("_pipe") || format == "webp_pipe" ||
            video.str("codec_name") in IMAGE_CODECS && duration <= 0.1)
        val (w, h) = video?.let { displaySize(it) } ?: (0 to 0)
        when {
            video == null && audio -> Probe(MediaKind.Audio, (duration * 1e6).toLong(), 0, 0, true)
            video == null -> throw MediaException("No video or audio found in the file")
            isImage -> (if (rotation(video) == 0 && turned(file)) h to w else w to h).let { (iw, ih) -> Probe(MediaKind.Image, 0, iw, ih, false, alpha = video.str("pix_fmt").orEmpty().let { "a" in it.removePrefix("pal") || it == "pal8" }) }
            // A video lasts as long as its picture: phones often record audio a few ms past the last
            // frame, and the container then reports the longer track, which no renderer can show.
            else -> {
                val picture = video.str("duration")?.toDoubleOrNull()?.takeIf { it > 0 }
                // A transparent video (a cut-out person): ProRes 4444 or similar, or VP9 marked with alpha_mode.
                val alpha = video.str("pix_fmt").orEmpty().let { it.startsWith("yuva") || it.startsWith("gbrap") || it.startsWith("rgba") || it.startsWith("argb") || it.startsWith("bgra") } ||
                    video["tags"]?.jsonObject?.str("alpha_mode") == "1"
                Probe(MediaKind.Video, ((if (picture != null && duration > 0) minOf(picture, duration) else picture ?: duration) * 1e6).toLong(), w, h, audio, alpha = alpha)
            }
        }
    }

    /**
     * A light H.264 copy for streaming previews: short side [Config.proxyShortSide], a key frame every 0.5 s, no B-frames.
     * Change [PROXY_VERSION] with the video's encoding, so the proxies already made follow.
     */
    suspend fun makeProxy(source: Path, probe: Probe, target: Path) = withContext(Dispatchers.IO) {
        val tmp = target.resolveSibling("proxy.tmp.mp4")
        val s = config.proxyShortSide
        val scale = "scale='if(gt(iw,ih),-2,min($s,iw))':'if(gt(iw,ih),min($s,ih),-2)'"
        when (probe.kind) {
            MediaKind.Image -> {
                if (probe.alpha) {
                    run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vf", "$scale,format=rgba", "-frames:v", "1", target.resolveSibling(ALPHA_PROXY).toString()), 120)
                    return@withContext
                }
                run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vf", scale, "-frames:v", "1", "-q:v", "4", target.resolveSibling("proxy.jpg").toString()), 120)
                return@withContext
            }
            MediaKind.Audio -> {
                run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vn", "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", target.resolveSibling("proxy.m4a").toString()), 1800)
                return@withContext
            }
            MediaKind.Video -> Unit
        }
        // A fixed keyframe grid and nothing in between (no scene-cut keyframes): the app trusts it (Limits.PROXY_KEYFRAME_US).
        val gop = (Limits.PROXY_FPS * Limits.PROXY_KEYFRAME_US / 1_000_000).toString()
        // No B-frames: Media3 ends a clip at the first frame past its end in decode order, so the B-frames stored after that
        // one never show and the picture stops up to 3 frames early at a cut.
        val video = if (config.proxyEncoder == "nvenc")
            listOf("-c:v", "h264_nvenc", "-preset", "p4", "-cq", "30", "-g", gop, "-bf", "0", "-no-scenecut", "1", "-forced-idr", "1")
        else
            listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "28", "-g", gop, "-keyint_min", gop, "-sc_threshold", "0", "-bf", "0")
        val cmd = listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-map", "0:v:0", "-map", "0:a:0?",
            "-vf", "${flatten(probe)}$scale,format=yuv420p", "-r", Limits.PROXY_FPS.toString()) + video +
            listOf("-c:a", "aac", "-b:a", "96k", "-ac", "2", "-movflags", "+faststart", tmp.toString())
        run(cmd, 3600)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun makeThumbnail(source: Path, probe: Probe, target: Path) = withContext(Dispatchers.IO) {
        if (probe.kind == MediaKind.Audio) return@withContext
        if (probe.alpha) {
            // A sticker, or an overlay with its background removed, is drawn over the video from its thumbnail, big enough
            // to fill a phone's preview.
            run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-frames:v", "1",
                "-vf", "scale='min(512,iw)':'min(512,ih)':force_original_aspect_ratio=decrease,format=rgba", target.resolveSibling(ALPHA_THUMBNAIL).toString()), 120)
            return@withContext
        }
        val at = if (probe.kind == MediaKind.Video) minOf(1.0, probe.durationUs / 2e6) else 0.0
        val seek = if (probe.kind == MediaKind.Video) listOf("-ss", "%.3f".format(at)) else emptyList()
        run(listOf(config.ffmpeg, "-y", "-v", "error") + seek + listOf("-i", source.toString(), "-frames:v", "1", "-vf", "scale=-2:320", "-q:v", "5", target.toString()), 120)
    }

    /** [frames] evenly spaced frames, [height] px tall, side by side in one image. */
    /**
     * The sound's peaks, [Waveform.PER_SECOND] a second as one byte each ([Waveform.level]), for the timeline.
     * ffmpeg decodes to 8 kHz mono; this reads the samples as they stream so a long file never sits in memory.
     */
    suspend fun makeWaveform(source: Path, target: Path) = withContext(Dispatchers.IO) {
        val rate = 8_000
        val window = rate / Waveform.PER_SECOND
        val p = ProcessBuilder(listOf(config.ffmpeg, "-v", "error", "-i", source.toString(), "-vn", "-ac", "1", "-ar", "$rate", "-f", "s16le", "-"))
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = java.io.ByteArrayOutputStream()
        p.inputStream.buffered().use { input ->
            var peak = 0; var n = 0
            while (true) {
                val lo = input.read(); if (lo < 0) break
                val hi = input.read(); if (hi < 0) break
                val v = kotlin.math.abs(((hi shl 8) or lo).toShort().toInt())
                if (v > peak) peak = v
                if (++n == window) { out.write(Waveform.level(peak / 32768.0)); peak = 0; n = 0 }
            }
            if (n > 0) out.write(Waveform.level(peak / 32768.0))
        }
        if (!p.waitFor(600, TimeUnit.SECONDS)) { p.destroyForcibly(); throw MediaException("ffmpeg timed out") }
        if (p.exitValue() != 0 || out.size() == 0) throw MediaException("No sound to draw")
        val tmp = target.resolveSibling("waveform.tmp")
        Files.write(tmp, out.toByteArray())
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** The sound of a video alone, for renderers that place sound only from audio files. Kept next to the original. */
    /**
     * The file's first sound as an audio file of its own, always stereo. The renderer spreads a mono sound file over
     * two channels at -3 dB (ffmpeg's centre mix level) but plays a video's mono sound at full level, so a mono
     * sound is copied to both channels as it is: the export then sounds as loud as the preview.
     */
    suspend fun extractAudio(source: Path, target: Path) = withContext(Dispatchers.IO) {
        if (Files.exists(target)) return@withContext
        val tmp = target.resolveSibling(target.fileName.toString() + ".tmp.m4a")
        val stereo = if (audioChannels(source) == 1) listOf("-af", "pan=stereo|c0=c0|c1=c0") else emptyList()
        run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-map", "0:a:0", "-vn") + stereo +
            listOf("-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", tmp.toString()), 1800)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Channels of the file's first sound, 0 when it has none. */
    suspend fun audioChannels(file: Path): Int = withContext(Dispatchers.IO) {
        run(listOf(config.ffprobe, "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=channels", "-of", "csv=p=0", file.toString()), 60)
            .trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull() ?: 0
    }

    suspend fun makeFilmstrip(source: Path, probe: Probe, target: Path, frames: Int = FILMSTRIP_FRAMES, height: Int = 120) = withContext(Dispatchers.IO) {
        if (probe.kind != MediaKind.Video || probe.durationUs <= 0) return@withContext
        val fps = frames / (probe.durationUs / 1e6)
        run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vf",
            flatten(probe) + "fps=%.6f,scale=-2:$height,tile=${frames}x1".format(fps), "-frames:v", "1", "-q:v", "6", target.toString()), 600)
    }

    /** A JPEG's EXIF quarter turn: ffprobe tells it on the frame, not on the stream, and ffmpeg applies it when it decodes. */
    private fun turned(photo: Path): Boolean {
        val out = run(listOf(config.ffprobe, "-v", "error", "-print_format", "json", "-select_streams", "v:0", "-read_intervals", "%+#1",
            "-show_entries", "frame=width:frame_side_data=rotation", photo.toString()), timeoutS = 60)
        val frame = Json.parseToJsonElement(out).jsonObject["frames"]?.jsonArray?.firstOrNull()?.jsonObject ?: return false
        val turn = frame["side_data_list"]?.jsonArray?.firstNotNullOfOrNull { it.jsonObject["rotation"]?.jsonPrimitive?.intOrNull } ?: 0
        return Math.floorMod(turn, 180) == 90
    }

    private fun displaySize(s: JsonObject): Pair<Int, Int> {
        val w = s["width"]?.jsonPrimitive?.intOrNull ?: 0
        val h = s["height"]?.jsonPrimitive?.intOrNull ?: 0
        return if (Math.floorMod(rotation(s), 180) == 90) h to w else w to h
    }

    /** The turn a stream declares, in degrees. */
    private fun rotation(s: JsonObject): Int =
        s["side_data_list"]?.jsonArray?.firstNotNullOfOrNull { it.jsonObject["rotation"]?.jsonPrimitive?.intOrNull }
            ?: s["tags"]?.jsonObject?.get("rotate")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0

    /** A transparent video plays over black in the preview, as on the bottom of the export: its colour times its alpha. */
    private fun flatten(probe: Probe) = if (probe.kind == MediaKind.Video && probe.alpha) "format=yuva444p,premultiply=inplace=1," else ""

    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private fun run(cmd: List<String>, timeoutS: Long): String {
        log.debug("run {}", cmd.joinToString(" "))
        val p = ProcessBuilder(cmd).redirectErrorStream(false).start()
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) { p.destroyForcibly(); throw MediaException("${cmd.first()} timed out") }
        if (p.exitValue() != 0) throw MediaException("${cmd.first()} failed: ${err.lines().lastOrNull { it.isNotBlank() } ?: "exit ${p.exitValue()}"}")
        return out
    }

    companion object {
        const val FILMSTRIP_FRAMES = 10
        /** How [makeProxy] encodes video; 1 is the first without B-frames, 0 whatever came before. */
        const val PROXY_VERSION = 1
        /** Previews of a picture with transparency are PNG, kept beside the JPEG names the others use. */
        const val ALPHA_THUMBNAIL = "thumbnail.png"
        const val ALPHA_PROXY = "proxy.png"
        private val IMAGE_CODECS = setOf("mjpeg", "png", "webp", "bmp", "tiff", "gif", "heic", "hevc_image", "av1_image")
    }
}
