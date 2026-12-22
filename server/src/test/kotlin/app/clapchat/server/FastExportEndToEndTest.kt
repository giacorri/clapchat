package app.clapchat.server

import app.clapchat.server.backend.FfmpegBackend
import app.clapchat.server.backend.OpenChatCutBackend
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class FastExportEndToEndTest {
    @Test
    fun CC_EXPORT_08_eachFastFeatureMatchesTheConfiguredRenderer() = runBlocking {
        assumeTrue(System.getenv("CLAPCHAT_FAST_E2E") == "1", "Set CLAPCHAT_FAST_E2E=1 and configure the reference renderer")
        val config = Config.fromEnv()
        require(!config.openChatCut.token.isNullOrBlank()) { "Set OPENCHATCUT_MCP_TOKEN for the real renderer" }
        val scratch = Files.createTempDirectory("clapchat-fast-parity")
        val outputs = System.getenv("CLAPCHAT_E2E_OUTPUT")?.let { Files.createDirectories(Path.of(it)) } ?: scratch
        val backendDir = Files.createDirectory(scratch.resolve("backend"))
        val selected = System.getenv("CLAPCHAT_FAST_CASES")?.split(',')?.map { it.trim() }?.toSet()
        val differences = mutableListOf<String>()
        try {
            HttpClient(CIO) {
                install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 10_000 }
            }.use { http ->
                val reference = OpenChatCutBackend(config.openChatCut, http, backendDir)
                val fast = FfmpegBackend(reference, config.ffmpeg, config.ffprobe)
                FastExportFixtures(config, config.mediaDir, realFile = System.getenv("CLAPCHAT_FAST_SOURCE")?.let(Path::of)).use { fixtures ->
                    val cases = fixtures.cases(outputs, selected)
                    require(selected == null || (selected.isNotEmpty() && cases.keys.containsAll(selected))) { "Unknown parity case in CLAPCHAT_FAST_CASES" }
                    for ((name, request) in cases.filterKeys { selected == null || it in selected }) {
                        val baseline = outputs.resolve("reference-$name.mp4")
                        val start = TimeSource.Monotonic.markNow()
                        try {
                            reference.render(request.copy(output = baseline)) {}
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            differences += "$name/reference: ${e.message}"
                            continue
                        }
                        val referenceTime = start.elapsedNow()
                        try {
                            val fastStart = TimeSource.Monotonic.markNow()
                            fast.renderFast(request)
                            println("$name render time: ${fastStart.elapsedNow()} (reference $referenceTime)")
                            differences += compareExports(config, name, request.output, baseline, request.fps)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            differences += "$name: ${e.message}"
                        }
                    }
                }
            }
        } finally {
            Files.list(backendDir).use { paths ->
                paths.forEach { println("Backend project link: ${Files.readString(it)}") }
            }
            scratch.toFile().deleteRecursively()
        }
        assertTrue(differences.isEmpty(), differences.joinToString("\n"))
    }

    private fun compareExports(config: Config, name: String, fast: Path, reference: Path, fps: Int): List<String> {
        val label = name
        val differences = mutableListOf<String>()
        val actual = videoInfo(config, fast)
        val expected = videoInfo(config, reference)
        println("$label video: fast=$actual reference=$expected")
        for (field in listOf("width", "height", "avg_frame_rate", "nb_read_frames")) {
            if (actual[field] != expected[field]) differences += "$label $field: fast=${actual[field]}, reference=${expected[field]}"
        }
        if (actual["width"] == expected["width"] && actual["height"] == expected["height"]) {
            // The reference shows its editor's dark checkerboard where no clip covers the frame; the preview and this
            // engine leave it black. What is that dark counts as black on both sides, the rest must match.
            val scores = frameSsim(config, fast, reference, DARK_IS_BLACK.takeIf { name in UNCOVERED })
            println("$label SSIM per frame: ${scores.joinToString()}")
            if (scores.size != actual["nb_read_frames"]?.toIntOrNull()) differences += "$label SSIM sample count: ${scores.size}"
            if (scores.isEmpty() || scores.min() < 0.97) differences += "$label whole-frame SSIM min: ${scores.minOrNull()}"
            if (name in setOf("text", "captions", "combined", "phone-combined", "real")) {
                val region = if (name == "captions") "crop=iw*0.9:ih*0.35:iw*0.05:ih*0.6"
                    else "crop=iw*0.9:ih*0.45:iw*0.05:ih*0.275"
                val local = frameSsim(config, fast, reference, listOfNotNull(region, DARK_IS_BLACK.takeIf { name in UNCOVERED }).joinToString(","))
                println("$label text-region SSIM per frame: ${local.joinToString()} (minimum ${local.minOrNull()})")
                if (local.isEmpty() || local.min() < 0.97) differences += "$label text-region SSIM min: ${local.minOrNull()}"
                if (local.size != scores.size) differences += "$label incomplete text-region SSIM"
            }
        }
        val a = audioInfo(config, fast)
        val b = audioInfo(config, reference)
        if (a == null || b == null) {
            println("$label audio: fast=$a reference=$b")
            if (a != b) differences += "$label audio presence differs"
        } else {
            for (field in listOf("codec_name", "sample_rate", "channels")) {
                if (a[field] != b[field]) differences += "$label audio $field: fast=${a[field]}, reference=${b[field]}"
            }
            val fastPcm = decodeMonoPcm(config, fast)
            val referencePcm = decodeMonoPcm(config, reference)
            val offset = envelopeOffsetMs(fastPcm, referencePcm)
            val fastDb = loudness(config, fast)
            val referenceDb = loudness(config, reference)
            val delta = fastDb - referenceDb
            println("$label audio offset ${offset}ms, loudness fast=$fastDb LUFS reference=$referenceDb LUFS delta=$delta dB, " +
                "decoded duration fast=${fastPcm.size / 48_000.0}s reference=${referencePcm.size / 48_000.0}s")
            if (abs(offset) >= 1000.0 / fps) differences += "$label audio offset: ${offset}ms"
            if (!delta.isFinite() || abs(delta) > 0.5) differences += "$label audio loudness difference: $delta dB"
            if (abs(fastPcm.size - referencePcm.size) >= 48_000.0 / fps) differences += "$label audio duration differs by a frame"
        }
        return differences
    }

    private companion object {
        val UNCOVERED = setOf("placement", "phone-combined", "real")
        const val DARK_IS_BLACK = "lutyuv=y='if(lt(val,52),16,val)'"
    }

    private fun loudness(config: Config, file: Path): Double {
        val log = Files.createTempFile("clapchat-loudness-", ".log")
        return try {
            fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-i", file.toString(), "-vn", "-af",
                "ebur128=metadata=1,ametadata=mode=print:key=lavfi.r128.I:file=$log", "-f", "null", "-")
            val result = Regex("lavfi.r128.I=(-?[0-9.]+)").findAll(Files.readString(log)).lastOrNull()
            requireNotNull(result) { "No integrated loudness measurements" }.groupValues[1].toDouble()
        } finally {
            Files.deleteIfExists(log)
        }
    }

    // The chirp fixtures have nonperiodic envelopes. A normalized correlation over 1 ms buckets
    // separates a timing shift from a gain change, even when the encoders use different AAC priming.
    private fun envelopeOffsetMs(actual: ShortArray, expected: ShortArray): Int {
        fun envelope(samples: ShortArray) = DoubleArray(samples.size / 48) { i ->
            rms(samples, i * 48, (i + 1) * 48)
        }
        val a = envelope(actual)
        val b = envelope(expected)
        fun score(lag: Int): Double {
            var dot = 0.0
            var powerA = 0.0
            var powerB = 0.0
            for (i in b.indices) {
                val x = a.getOrElse(i + lag) { 0.0 }
                val y = b[i]
                dot += x * y
                powerA += x * x
                powerB += y * y
            }
            return if (powerA == 0.0 || powerB == 0.0) -1.0 else dot / sqrt(powerA * powerB)
        }
        if (a.all { it < 1 } && b.all { it < 1 }) return 0
        if (a.all { it < 1 } || b.all { it < 1 }) return 100
        return (-100..100).maxBy(::score)
    }
}

internal fun frameSsim(config: Config, a: Path, b: Path, crop: String? = null): List<Double> {
    val cropFilter = crop?.let { ",$it" }.orEmpty()
    val graph = "[0:v]settb=AVTB,setpts=PTS-STARTPTS$cropFilter[a];" +
        "[1:v]settb=AVTB,setpts=PTS-STARTPTS$cropFilter[b];[a][b]ssim=stats_file=-:shortest=1"
    val result = fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-filter_complex_threads", "1",
        "-threads", "2", "-i", a.toString(), "-threads", "2", "-i", b.toString(), "-filter_complex", graph, "-an", "-f", "null", "-")
    return Regex("All:([0-9.]+)").findAll(result.decodeToString()).map { it.groupValues[1].toDouble() }.toList()
}

internal fun videoInfo(config: Config, file: Path) = streamInfo(config, file, "v:0", "-count_frames",
    "stream=codec_name,width,height,avg_frame_rate,nb_read_frames,color_space,color_transfer,color_primaries,color_range,duration,bit_rate")

internal fun audioInfo(config: Config, file: Path) =
    streamInfo(config, file, "a:0", "-show_streams", "stream=codec_name,sample_rate,channels,duration").takeIf { it.isNotEmpty() }

private fun streamInfo(config: Config, file: Path, stream: String, option: String, fields: String): Map<String, String> =
    fastCommand(config.ffprobe, "-v", "error", "-select_streams", stream, option, "-show_entries", fields,
        "-of", "default=noprint_wrappers=1", file.toString()).decodeToString().lineSequence()
        .filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

internal fun decodeMonoPcm(config: Config, file: Path, filter: String? = null): ShortArray {
    val audioFilter = if (filter == null) emptyArray() else arrayOf("-af", filter)
    val bytes = fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-i", file.toString(), "-map", "0:a:0", "-vn", *audioFilter,
        "-ac", "1", "-ar", "48000", "-f", "s16le", "-")
    return ShortArray(bytes.size / 2).also { ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
}

internal fun rms(samples: ShortArray, from: Int, end: Int): Double {
    require(from in samples.indices && end in (from + 1)..samples.size)
    var sum = 0.0
    for (sample in from until end) sum += samples[sample].toDouble() * samples[sample]
    return sqrt(sum / (end - from))
}
