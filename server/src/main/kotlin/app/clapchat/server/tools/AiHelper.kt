package app.clapchat.server.tools

import app.clapchat.shared.model.Crop
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.absolutePathString
import kotlin.io.path.createDirectories

@Serializable
data class AiCheck(
    val ok: Boolean = false,
    val whisper: Boolean = false,
    val opencv: Boolean = false,
    /** onnxruntime is there, for Remove background and Reframe. */
    val matte: Boolean = false,
    val versions: Map<String, String> = emptyMap(),
    val errors: Map<String, String> = emptyMap(),
)

@Serializable
data class Transcript(val language: String? = null, val duration: Double = 0.0, val words: List<TranscriptWord> = emptyList())

@Serializable
data class TranscriptWord(val text: String, val start: Double, val end: Double, val p: Double = 1.0)

@Serializable
private data class Transcripts(val results: List<Transcript>)

/** One sample per 1/[fps] s of source: where the view should be along its axis, and whether the person is [TrackSample.seen] there. */
@Serializable
data class Track(val method: String, val fps: Double, val samples: List<TrackSample>)

@Serializable
data class TrackSample(val at: Double? = null, val seen: Boolean = false)

@Serializable
data class MatteStats(val frames: Int = 0, val provider: String = "", val msPerFrame: Double = 0.0,
    /** Set when nothing was written, for what stands still: "still" (nothing moves), "moving" (nothing stands still) or "short". */
    val error: String? = null)

/** [error] is set when nothing was written: "plain" (no detail to follow), "lost" or "far" (needs too much zoom). */
@Serializable
data class LockStats(val error: String? = null, val frames: Int = 0, val found: Double = 0.0, val zoom: Double = 1.0, val held: Boolean = true)

/** The Python side (server/tools/clapchat_ai.py): speech recognition and subject tracking. */
class AiHelper(private val config: ToolsConfig, private val proc: Proc, private val ffmpeg: String, workDir: Path) {
    private val log = LoggerFactory.getLogger(AiHelper::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    /** The script to run: the configured one, or the bundled copy written into [workDir]. */
    val script: String = config.helper ?: run {
        val target = workDir.createDirectories().resolve("clapchat_ai.py")
        val res = AiHelper::class.java.getResourceAsStream("/clapchat/clapchat_ai.py") ?: error("clapchat_ai.py is missing from the server build")
        res.use { Files.copy(it, target, StandardCopyOption.REPLACE_EXISTING) }
        target.absolutePathString()
    }

    suspend fun check(): AiCheck = runCatching {
        json.decodeFromString(AiCheck.serializer(), proc.run(listOf(config.python, script, "check"), timeoutS = 120).stdout)
    }.getOrElse {
        log.info("Speech and tracking tools are off: {}", it.message)
        AiCheck(errors = mapOf("python" to (it.message ?: "Python helper not runnable")))
    }.also {
        if (!it.ok) log.info("AI helper check: whisper={} opencv={} {}", it.whisper, it.opencv, it.errors)
    }

    /** Words in each of [audios] (16 kHz mono WAV), one transcript per file. */
    suspend fun transcribe(audios: List<Path>, language: String?, fillers: Boolean, progress: (Double) -> Unit): List<Transcript> {
        val cmd = listOf(config.python, script, "transcribe", "--audio") + audios.map { it.absolutePathString() } + listOf(
            "--model", config.whisperModel, "--device", config.whisperDevice, "--compute-type", config.whisperComputeType,
            "--threads", config.threads.toString(),
        ) + (config.modelsDir?.let { listOf("--model-dir", it) } ?: emptyList()) +
            (language?.let { listOf("--language", it) } ?: emptyList()) + (if (fillers) listOf("--fillers") else emptyList())
        val out = proc.run(cmd, failure = "Speech recognition failed. Check the server log.", onStderr = { parseProgress(it)?.let(progress) })
        return json.decodeFromString(Transcripts.serializer(), out.stdout.lines().last { it.isNotBlank() }).results
    }

    /**
     * Where a view that shows [window] of the picture along [axis] ("x" or "y") should be across a window of [video]: on
     * the main person, else on the best still view. [width] x [height] is the size of the part of the picture in [crop].
     */
    suspend fun track(video: Path, startS: Double, endS: Double, width: Int, height: Int, crop: Crop?, axis: String, window: Double, fps: Double, progress: (Double) -> Unit): Track {
        val cmd = listOf(config.python, script, "track", "--video", video.absolutePathString(),
            "--start", "%.3f".format(java.util.Locale.ROOT, startS), "--end", "%.3f".format(java.util.Locale.ROOT, endS),
            "--width", width.toString(), "--height", height.toString(), "--axis", axis, "--window", "%.6f".format(java.util.Locale.ROOT, window),
            "--fps", fps.toString(), "--threads", config.threads.toString(), "--ffmpeg", ffmpeg) +
            (crop?.let { c -> listOf("--crop") + listOf(c.left, c.top, c.right, c.bottom).map { "%.6f".format(java.util.Locale.ROOT, it) } } ?: emptyList()) +
            (config.personModel?.let { listOf("--model", it) } ?: emptyList()) +
            (config.modelsDir?.let { listOf("--model-dir", it) } ?: emptyList())
        val out = proc.run(cmd, failure = "Following the subject failed. Check the server log.", onStderr = { parseProgress(it)?.let(progress) })
        return json.decodeFromString(Track.serializer(), out.stdout.lines().last { it.isNotBlank() })
    }

    /**
     * The person, or what stands [still], cut out of [startS, endS] of [video] at [width] x [height], over [backdrop] ("clear", "blur" or "color"),
     * written by ffmpeg with [encoder] (output arguments, the raw frames come in as input 0).
     */
    suspend fun matte(still: Boolean, video: Path, startS: Double, endS: Double, width: Int, height: Int, fpsText: String, backdrop: String, color: String?,
                      encoder: List<String>, progress: (Double) -> Unit): MatteStats {
        val cmd = listOf(config.python, script, if (still) "still" else "matte", "--video", video.absolutePathString(),
            "--start", "%.6f".format(java.util.Locale.ROOT, startS), "--end", "%.6f".format(java.util.Locale.ROOT, endS),
            "--width", width.toString(), "--height", height.toString(), "--fps", fpsText, "--backdrop", backdrop,
            "--threads", config.threads.toString(), "--ffmpeg", ffmpeg) +
            (color?.let { listOf("--color", it) } ?: emptyList()) +
            (if (still) emptyList() else listOf("--device", config.matteDevice) +
                (config.matteModel?.let { listOf("--model", it) } ?: emptyList()) +
                (config.modelsDir?.let { listOf("--model-dir", it) } ?: emptyList())) + listOf("--") + encoder
        val out = proc.run(cmd, failure = "Removing the background failed. Check the server log.", onStderr = { parseProgress(it)?.let(progress) })
        return json.decodeFromString(MatteStats.serializer(), out.stdout.lines().last { it.isNotBlank() })
    }

    /**
     * [startS, endS] of [video] with each frame moved so [box] (as it is [atS] seconds into the window) stays in one
     * place, written by ffmpeg with [encoder] like [matte]. [work] takes a temporary copy of the frames.
     */
    suspend fun lock(video: Path, startS: Double, endS: Double, atS: Double, box: Crop, width: Int, height: Int, fpsText: String, work: Path,
                     encoder: List<String>, progress: (Double) -> Unit): LockStats {
        fun n(v: Double) = "%.6f".format(java.util.Locale.ROOT, v)
        val cmd = listOf(config.python, script, "lock", "--video", video.absolutePathString(), "--start", n(startS), "--end", n(endS), "--at", n(atS),
            "--box", n(box.left), n(box.top), n(box.right), n(box.bottom), "--width", width.toString(), "--height", height.toString(),
            "--fps", fpsText, "--work", work.absolutePathString(), "--ffmpeg", ffmpeg, "--") + encoder
        val out = proc.run(cmd, failure = "Holding the subject still failed. Check the server log.", onStderr = { parseProgress(it)?.let(progress) })
        return json.decodeFromString(LockStats.serializer(), out.stdout.lines().last { it.isNotBlank() })
    }

    private fun parseProgress(line: String) = line.takeIf { it.startsWith("PROGRESS ") }?.removePrefix("PROGRESS ")?.toDoubleOrNull()
}
