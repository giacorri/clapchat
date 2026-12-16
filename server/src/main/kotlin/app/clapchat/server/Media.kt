package app.clapchat.server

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

data class Probe(val kind: MediaKind, val durationUs: Long, val width: Int, val height: Int, val hasAudio: Boolean)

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
            isImage -> Probe(MediaKind.Image, 0, w, h, false)
            // A video lasts as long as its picture: phones often record audio a few ms past the last
            // frame, and the container then reports the longer track, which no renderer can show.
            else -> {
                val picture = video.str("duration")?.toDoubleOrNull()?.takeIf { it > 0 }
                Probe(MediaKind.Video, ((if (picture != null && duration > 0) minOf(picture, duration) else picture ?: duration) * 1e6).toLong(), w, h, audio)
            }
        }
    }

    /** A light H.264 copy for streaming previews: short side [Config.proxyShortSide], a key frame every 0.5 s. */
    suspend fun makeProxy(source: Path, probe: Probe, target: Path) = withContext(Dispatchers.IO) {
        val tmp = target.resolveSibling("proxy.tmp.mp4")
        val s = config.proxyShortSide
        val scale = "scale='if(gt(iw,ih),-2,min($s,iw))':'if(gt(iw,ih),min($s,ih),-2)'"
        when (probe.kind) {
            MediaKind.Image -> {
                run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vf", scale, "-frames:v", "1", "-q:v", "4", target.resolveSibling("proxy.jpg").toString()), 120)
                return@withContext
            }
            MediaKind.Audio -> {
                run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vn", "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", target.resolveSibling("proxy.m4a").toString()), 1800)
                return@withContext
            }
            MediaKind.Video -> Unit
        }
        val video = if (config.proxyEncoder == "nvenc")
            listOf("-c:v", "h264_nvenc", "-preset", "p4", "-cq", "30", "-g", "15", "-bf", "0")
        else
            listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "28", "-g", "15", "-keyint_min", "15", "-sc_threshold", "0")
        val cmd = listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-map", "0:v:0", "-map", "0:a:0?",
            "-vf", "$scale,format=yuv420p", "-r", "30") + video +
            listOf("-c:a", "aac", "-b:a", "96k", "-ac", "2", "-movflags", "+faststart", tmp.toString())
        run(cmd, 3600)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }

    suspend fun makeThumbnail(source: Path, probe: Probe, target: Path) = withContext(Dispatchers.IO) {
        if (probe.kind == MediaKind.Audio) return@withContext
        val at = if (probe.kind == MediaKind.Video) minOf(1.0, probe.durationUs / 2e6) else 0.0
        val seek = if (probe.kind == MediaKind.Video) listOf("-ss", "%.3f".format(at)) else emptyList()
        run(listOf(config.ffmpeg, "-y", "-v", "error") + seek + listOf("-i", source.toString(), "-frames:v", "1", "-vf", "scale=-2:320", "-q:v", "5", target.toString()), 120)
    }

    /** [frames] evenly spaced frames, [height] px tall, side by side in one image. */
    suspend fun makeFilmstrip(source: Path, probe: Probe, target: Path, frames: Int = FILMSTRIP_FRAMES, height: Int = 120) = withContext(Dispatchers.IO) {
        if (probe.kind != MediaKind.Video || probe.durationUs <= 0) return@withContext
        val fps = frames / (probe.durationUs / 1e6)
        run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", source.toString(), "-vf",
            "fps=%.6f,scale=-2:$height,tile=${frames}x1".format(fps), "-frames:v", "1", "-q:v", "6", target.toString()), 600)
    }

    private fun displaySize(s: JsonObject): Pair<Int, Int> {
        val w = s["width"]?.jsonPrimitive?.intOrNull ?: 0
        val h = s["height"]?.jsonPrimitive?.intOrNull ?: 0
        val rotation = s["side_data_list"]?.jsonArray?.firstNotNullOfOrNull { it.jsonObject["rotation"]?.jsonPrimitive?.intOrNull }
            ?: s["tags"]?.jsonObject?.get("rotate")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        return if (Math.floorMod(rotation, 180) == 90) h to w else w to h
    }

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
        private val IMAGE_CODECS = setOf("mjpeg", "png", "webp", "bmp", "tiff", "gif", "heic", "hevc_image", "av1_image")
    }
}
