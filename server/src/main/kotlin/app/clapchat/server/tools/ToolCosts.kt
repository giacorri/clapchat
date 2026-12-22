package app.clapchat.server.tools

import app.clapchat.server.ApiFailure
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ToolEstimate
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.math.ceil
import kotlin.math.max

/**
 * One step a tool is about to do. Its time and the size of its file grow with [units]: millions of pixels, counted over
 * every frame it writes. [scratch] is what it needs on the disk beside its file while it works, for [copies] of the file too.
 */
data class ToolStep(val kind: String, val units: Double, val scratch: Long = 0, val copies: Int = 0, val resultBytes: Long? = null)

/**
 * How long a tool will take and whether its files fit on the disk, told before it starts: a clip has no longest length. The
 * first guess is what a desktop computer took; from then on it follows what the jobs of this server really took.
 */
class ToolCosts(private val learned: Path, private val workDir: Path, private val mediaDir: Path, private val reserveBytes: Long,
                private val freeBytes: (Path) -> Long = { Files.getFileStore(it).usableSpace }) {
    /** Seconds and bytes a unit. */
    @Serializable
    data class Rate(val seconds: Double, val bytes: Double)

    private val rates = HashMap(FIRST).apply {
        if (learned.exists()) runCatching { Json.decodeFromString<Map<String, Rate>>(learned.readText()) }.onSuccess { putAll(it) }
    }

    @Synchronized private fun rate(step: ToolStep) = rates[step.kind] ?: Rate(0.05, H264_BYTES)
    private fun result(step: ToolStep): Long = step.resultBytes ?: (step.units * rate(step).bytes).toLong()

    fun seconds(steps: List<ToolStep>): Double = steps.sumOf { it.units * rate(it).seconds }

    fun estimate(steps: List<ToolStep>): ToolEstimate {
        val results = steps.sumOf(::result)
        val peak = results + (steps.maxOfOrNull { it.scratch + it.copies * result(it) } ?: 0)
        // Files are made in the work folder and moved to the media folder, which can be on another disk.
        val missing = max(peak - (freeBytes(workDir) - reserveBytes), results - (freeBytes(mediaDir) - reserveBytes))
        return ToolEstimate(ceil(seconds(steps)).toLong(), peak, if (missing <= 0) null else
            "Not enough space on the server: this needs about ${gigabytes(peak)}. Free ${gigabytes(missing)} more, or trim or split the clip.")
    }

    fun check(steps: List<ToolStep>) {
        estimate(steps).problem?.let { throw ApiFailure(413, ApiError(ErrorCodes.NO_SPACE, it)) }
    }

    /** What [steps] really took: the next guess moves half way there. */
    @Synchronized fun learn(steps: List<ToolStep>, seconds: Double, lastResult: Long?) {
        val guessed = seconds(steps)
        if (guessed <= 0) return
        steps.forEachIndexed { i, step ->
            val old = rate(step)
            val bytes = lastResult?.takeIf { i == steps.lastIndex && step.resultBytes == null && step.units > 0 }?.let { it / step.units }
            rates[step.kind] = Rate(old.seconds * (1 + seconds / guessed) / 2, if (bytes == null) old.bytes else (old.bytes + bytes) / 2)
        }
        learned.writeText(Json.encodeToString<Map<String, Rate>>(rates))
    }

    companion object {
        const val REVERSE = "reverse"
        const val FLIP = "flip"
        const val DENOISE = "denoise"
        const val STEADY = "stabilize"
        const val HOLD = "hold-subject"
        const val CUT_OUT = "cut-out"
        const val BACKDROP = "backdrop"
        const val STILL = "keep-still"
        const val SLOW = "slow-motion"
        const val SLOW_RIFE = "slow-motion-rife"

        /** H.264 as the tools write it, a detailed moving picture. */
        private const val H264_BYTES = 40_000.0
        /** A 10 s piece of a 3840×2880, 48 fps camera file on an M2 Pro. */
        private val FIRST = mapOf(
            REVERSE to Rate(0.0115, H264_BYTES), FLIP to Rate(0.008, H264_BYTES), DENOISE to Rate(0.001, 0.0),
            STEADY to Rate(0.05, H264_BYTES), HOLD to Rate(0.03, H264_BYTES),
            // ProRes 4444: about 19 MB a second at 1080p.
            CUT_OUT to Rate(0.054, 305_000.0), BACKDROP to Rate(0.11, H264_BYTES), STILL to Rate(0.11, 305_000.0),
            SLOW to Rate(1.0, H264_BYTES), SLOW_RIFE to Rate(0.05, H264_BYTES),
        )

        fun gigabytes(bytes: Long): String = if (bytes >= 1_000_000_000) "%.1f GB".format(Locale.ROOT, bytes / 1e9) else "${(bytes + 999_999) / 1_000_000} MB"
    }
}
