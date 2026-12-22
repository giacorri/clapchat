package app.clapchat.server

import app.clapchat.server.backend.EditingBackend
import app.clapchat.server.backend.FfmpegBackend
import app.clapchat.server.backend.RenderAsset
import app.clapchat.server.backend.RenderProgress
import app.clapchat.server.backend.RenderRequest
import app.clapchat.server.backend.RenderResult
import app.clapchat.server.backend.SourceRotation
import app.clapchat.server.backend.sourceRotation
import app.clapchat.server.backend.volumeExpression
import app.clapchat.server.backend.whyNotFast
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.BackendStatus
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.ColorEffect
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SpeedCurve
import app.clapchat.shared.model.SpeedPoint
import app.clapchat.shared.model.StickerItem
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FfmpegBackendTest {
    @Test
    fun CC_EXPORT_08_whatFFmpegLeavesToTheOtherRendererSaysWhy() {
        val clip = Clip("clip", "video", 0, 2_000_000)
        val track = Track(Project.MAIN_TRACK_ID, TrackKind.Video, listOf(clip))
        val project = Project(id = "test", name = "Test", createdAt = 0, updatedAt = 0, format = AspectFormat.Square, tracks = listOf(track))
        val media = Asset("video", "clip", MediaKind.Video, 100, AssetState.Ready, 3_000_000, 1080, 1080)
        val request = RenderRequest(project, mapOf("video" to RenderAsset(media, Path.of("clip.mp4"), "mp4")), 1080, 30, output = Path.of("out.mp4"))
        assertNull(whyNotFast(request))
        fun clipRejection(c: Clip) = whyNotFast(request.copy(project = project.copy(tracks = listOf(track.copy(items = listOf(c))))))
        fun trackRejection(extra: Track) = whyNotFast(request.copy(project = project.copy(tracks = listOf(track, extra))))
        assertEquals("Clip transition", clipRejection(clip.copy(transitionOut = Transition(TransitionKind.Crossfade))))
        assertEquals("Clip keyframes", clipRejection(clip.copy(keyframes = listOf(KeyframeTrack(AnimatedProperty.X, emptyList())))))
        assertEquals("Clip effects or adjustments", clipRejection(clip.copy(effects = listOf(FilterEffect(FilterLook.Mono)))))
        assertEquals("Clip effects or adjustments", clipRejection(clip.copy(effects = listOf(ColorEffect(brightness = 0.9)))))
        val curve = SpeedCurve(listOf(SpeedPoint(0, 1.0), SpeedPoint(1_000_000, 1.5)))
        assertEquals("Clip speed curve", clipRejection(clip.copy(speedCurve = curve)))
        assertEquals("Baked speed curve", whyNotFast(request.copy(hadSpeedCurves = true)))
        assertEquals("See-through clip", clipRejection(clip.copy(transform = Transform(opacity = 0.5))))
        assertEquals("Turned clip", clipRejection(clip.copy(transform = Transform(rotation = 5.0))))
        assertEquals("Blurred canvas", clipRejection(clip.copy(blurFill = 30)))
        assertEquals("Overlay track", trackRejection(Track("overlay-1", TrackKind.Video, listOf(OverlayItem("overlay", "video", 0, 0, 1_000_000)))))
        assertEquals("Sticker track", trackRejection(Track(TimelineOps.STICKER_TRACK_ID, TrackKind.Video, listOf(StickerItem("sticker", "image", 0, 500_000)))))
        assertEquals("Video effects track", trackRejection(Track(TimelineOps.FX_TRACK_ID, TrackKind.Video, listOf(VideoFxItem("fx", VideoFx.Flash, 0, 500_000)))))
        val animated = TextItem("text", "Hello", 0, 1_000_000, keyframes = listOf(KeyframeTrack(AnimatedProperty.X, emptyList())))
        assertEquals("Animated text or caption", trackRejection(Track(TimelineOps.TEXT_TRACK_ID, TrackKind.Text, listOf(animated))))
        assertEquals("Unsupported output frame rate", whyNotFast(request.copy(fps = 60)))
        assertEquals("Unsupported output size", whyNotFast(request.copy(shortSide = 2160)))
        val large = media.copy(width = 3840, height = 2880)
        val ninety = project.copy(tracks = listOf(track.copy(items = List(90) { clip.copy(id = "clip$it") })))
        assertNull(whyNotFast(request.copy(project = ninety, assets = mapOf("video" to RenderAsset(large, Path.of("clip.mp4"), "mp4")))),
            "a long timeline of large clips is drawn in parts, not left to the slow renderer")
    }

    @Test
    fun CC_EXPORT_08_drawnAFewClipsAtATimeTheVideoIsTheSameToTheBit() = runBlocking {
        withMedia { folder, config, fixtures ->
            // One clip at a time, two at a time as memory comes and goes, and all at once.
            val none = FfmpegBackend(Fallback(), config.ffmpeg, config.ffprobe, freeMemory = { 0 })
            var asked = 0
            val some = FfmpegBackend(Fallback(), config.ffmpeg, config.ffprobe, freeMemory = { if (asked++ % 2 == 0) 0 else 30_000_000 })
            val all = FfmpegBackend(Fallback(), config.ffmpeg, config.ffprobe, freeMemory = { Long.MAX_VALUE })
            val cases = fixtures.cases(folder, setOf("late"))
            val clips = cases.getValue("speed").project.tracks[0].items + cases.getValue("combined").project.tracks[0].items + cases.getValue("clip-audio").project.tracks[0].items
            val combined = cases.getValue("combined")
            val many = combined.copy(output = folder.resolve("many.mp4"), assets = cases.values.fold(emptyMap()) { sum, r -> sum + r.assets },
                project = combined.project.copy(tracks = combined.project.tracks.map { t -> if (t.id == Project.MAIN_TRACK_ID) t.copy(items = clips.mapIndexed { i, c -> (c as Clip).copy(id = "c$i") }) else t }))
            for ((name, request) in cases.filterKeys { it in setOf("cuts", "photo", "canvas", "placement", "text", "speed", "clip-audio", "combined", "late") } + ("many" to many)) {
                fun sums(output: Path) = String(fastCommand(config.ffmpeg, "-v", "error", "-i", output.toString(), "-map", "0", "-c", "copy", "-f", "streamhash", "-hash", "md5", "-"))
                all.renderFast(request)
                val whole = sums(request.output)
                for ((how, backend) in listOf("one" to none, "some" to some)) {
                    val parts = request.copy(output = folder.resolve("$name-$how.mp4"))
                    val seen = mutableListOf<Double>()
                    backend.renderFast(parts) { seen += it.fraction }
                    assertEquals(whole, sums(parts.output), "$name drawn $how at a time; frames apart: ${apart(config, request.output, parts.output)}")
                    assertEquals(seen.sorted(), seen, "progress only goes forward")
                }
            }
        }
    }

    @Test
    fun CC_EXPORT_08_aRenderThatNoLongerMovesIsStoppedNotOneThatIsSlow() = runBlocking {
        withMedia { folder, config, fixtures ->
            val request = fixtures.cuts(folder.resolve("slow.mp4"))
            fun script(name: String, body: String) = folder.resolve(name).also { Files.writeString(it, "#!/bin/sh\n$body\n"); assertTrue(it.toFile().setExecutable(true)) }.toString()
            // As fast as it plays: two seconds, twice the time a stuck one gets.
            val fallback = Fallback()
            FfmpegBackend(fallback, script("steady", "exec '${config.ffmpeg}' -re \"$@\""), config.ffprobe, stallMs = 1_000).render(request) {}
            assertEquals(0, fallback.calls)
            val stuck = FfmpegBackend(fallback, script("stuck", "echo $$ > '$folder/stuck.pid'\necho frame=3\nexec sleep 100"), config.ffprobe, stallMs = 1_000)
            val started = System.currentTimeMillis()
            assertEquals(listOf("Written by fallback"), stuck.render(request) {}.warnings)
            assertTrue(System.currentTimeMillis() - started < 15_000)
            val full = FfmpegBackend(fallback, script("full", "echo 'av_interleaved_write_frame(): No space left on device' >&2; exit 1"), config.ffprobe)
            assertTrue("disk filled up" in assertFailsWith<app.clapchat.server.backend.BackendException> { full.render(request) {} }.message.orEmpty())
            assertEquals(1, fallback.calls, "the other renderer would fill it again")
            val pid = Files.readString(folder.resolve("stuck.pid")).trim().toLong()
            assertTrue(ProcessHandle.of(pid).map { !it.isAlive }.orElse(true), "the stuck process is gone")
        }
    }

    @Test
    fun CC_EXPORT_08_displayMatricesDistinguishAllQuarterTurnsFromReflections() {
        fun video(a: Int, b: Int, c: Int, d: Int, x: Int = 0, y: Int = 0) = Json.parseToJsonElement(
            """{"side_data_list":[{"side_data_type":"Display Matrix","displaymatrix":"00000000: $a $b 0\n00000001: $c $d 0\n00000002: $x $y 1073741824"}]}""",
        ).jsonObject
        val one = 65_536
        assertEquals(SourceRotation.None, sourceRotation(video(one, 0, 0, one)))
        assertEquals(SourceRotation.Clockwise, sourceRotation(video(0, one, -one, 0)))
        assertEquals(SourceRotation.Clockwise, sourceRotation(video(0, one, -one, 0, 1440 * one, 0)))
        assertEquals(SourceRotation.HalfTurn, sourceRotation(video(-one, 0, 0, -one)))
        assertEquals(SourceRotation.Counterclockwise, sourceRotation(video(0, -one, one, 0)))
        assertFailsWith<IllegalStateException> { sourceRotation(video(0, -one, -one, 0)) }
    }

    @Test
    fun CC_EXPORT_08_realMediaRendersEveryCandidateFeatureAndMeasuresCutsTextAndAudio() = runBlocking {
        withMedia { folder, config, fixtures ->
            val fallback = Fallback()
            val backend = FfmpegBackend(fallback, config.ffmpeg, config.ffprobe)
            val cases = fixtures.cases(folder, emptySet())
            for ((name, request) in cases) {
                try {
                    assertNull(whyNotFast(request))
                    backend.renderFast(request)
                    val info = videoInfo(config, request.output)
                    assertEquals("h264", info["codec_name"])
                    assertEquals("bt709", info["color_space"])
                    assertEquals("tv", info["color_range"])
                } catch (e: Exception) {
                    throw IllegalStateException("$name failed", e)
                }
            }
            assertEquals(0, fallback.calls)

            val cuts = cases.getValue("cuts")
            assertEquals("60", videoInfo(config, cuts.output)["nb_read_frames"])
            val sources = cuts.assets.values.map { it.original }
            val expected = folder.resolve("expected-cuts.mp4")
            fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-filter_complex_threads", "1",
                "-i", sources[0].toString(), "-i", sources[1].toString(),
                "-filter_complex", "[0:v]trim=start_frame=6:end_frame=36,setpts=PTS-STARTPTS[a];" +
                    "[1:v]trim=start_frame=12:end_frame=42,setpts=PTS-STARTPTS[b];[a][b]concat=n=2:v=1:a=0[v]",
                "-map", "[v]", "-threads", "2", "-c:v", "libx264", "-crf", "0", expected.toString())
            val ssim = frameSsim(config, cuts.output, expected)
            assertEquals(60, ssim.size)
            assertTrue(ssim[29] > 0.99 && ssim[30] > 0.99, "SSIM next to the cut: ${ssim[29]}, ${ssim[30]}")

            val text = cases.getValue("text")
            val baseline = folder.resolve("no-text.mp4")
            backend.renderFast(text.copy(project = text.project.copy(tracks = text.project.tracks.take(1)), output = baseline))
            val textScores = frameSsim(config, text.output, baseline, "crop=iw*0.66:ih*0.44:iw*0.17:ih*0.28")
            assertTrue(textScores[8] > 0.999 && textScores[9] < 0.97 && textScores[50] < 0.97 && textScores[51] > 0.999,
                "Text must alter pixels only while visible. Boundary SSIM: ${listOf(8, 9, 50, 51).map { textScores[it] }}")

            val clipAudio = cases.getValue("clip-audio")
            val samples = decodeMonoPcm(config, clipAudio.output)
            val input = decodeMonoPcm(config, clipAudio.assets.values.single().original)
            val outputDb = 20 * kotlin.math.log10(rms(samples, 4_800, 28_800) / rms(input, 14_400, 38_400))
            assertTrue(abs(outputDb - 20 * kotlin.math.log10(0.4)) < 0.5, "Clip gain was $outputDb dB")
            assertTrue(rms(samples, 72_000, 96_000) < 5, "Muted clip must remain silent")
            assertTrue(abs(samples.size / 48_000.0 - 2.4) < 1.0 / 30)
            val faded = decodeMonoPcm(config, cases.getValue("fades").output)
            val plain = decodeMonoPcm(config, cases.getValue("music").output)
            assertTrue(rms(faded, 5_760, 9_600) < rms(plain, 5_760, 9_600) * 0.4)
            assertTrue(rms(faded, 100_800, 104_000) < rms(plain, 100_800, 104_000) * 0.4)
            val musicBand = "bandpass=f=490:width_type=h:w=180"
            val music = decodeMonoPcm(config, cases.getValue("music").output, musicBand)
            val ducked = decodeMonoPcm(config, cases.getValue("ducking").output, musicBand)
            val underVoice = rms(ducked, 44_160, 62_400) / rms(music, 44_160, 62_400)
            val afterVoice = rms(ducked, 91_200, 100_800) / rms(music, 91_200, 100_800)
            assertTrue(underVoice in 0.2..0.45 && afterVoice in 0.9..1.1, "Ducking was $underVoice under voice and $afterVoice afterwards")
        }
    }

    @Test
    fun CC_EXPORT_08_encoderFailureFallsBackButCancellationDoesNot() = runBlocking {
        withMedia { folder, config, fixtures ->
            val fallback = Fallback()
            val request = fixtures.cuts(folder.resolve("cancel.mp4"))
            val missing = FfmpegBackend(fallback, folder.resolve("missing-ffmpeg").toString(), config.ffprobe)
            assertEquals(listOf("Written by fallback"), missing.render(request) {}.warnings)
            assertEquals(1, fallback.calls)
            val backend = FfmpegBackend(fallback, config.ffmpeg, config.ffprobe)
            val original = request.assets.values.first()
            val mirrored = folder.resolve("mirrored.mp4")
            fastCommand(config.ffmpeg, "-v", "error", "-display_hflip", "-i", original.original.toString(),
                "-c", "copy", mirrored.toString())
            val mirroredRequest = request.copy(assets = request.assets + (original.asset.id to original.copy(original = mirrored)))
            assertEquals(listOf("Written by fallback"), backend.render(mirroredRequest) {}.warnings)
            val disabled = FfmpegBackend(fallback, config.ffmpeg, config.ffprobe, enabled = false)
            assertEquals(listOf("Written by fallback"), disabled.render(request) {}.warnings)
            val slow = folder.resolve("slow-ffmpeg")
            val executable = "'" + config.ffmpeg.replace("'", "'\"'\"'") + "'"
            Files.writeString(slow, "#!/bin/sh\nprintf '%s\\n' \"\$\$\" > \"\$0.pid\"\nexec $executable -re \"\$@\"\n")
            assertTrue(slow.toFile().setExecutable(true))
            val running = FfmpegBackend(fallback, slow.toString(), config.ffprobe)
            var realFrame = false
            assertFailsWith<CancellationException> {
                running.render(request) {
                    if (it.fraction > 0.18) {
                        realFrame = true
                        throw CancellationException("Test cancelled an active FFmpeg export")
                    }
                }
            }
            assertTrue(realFrame)
            val pid = Files.readString(folder.resolve("slow-ffmpeg.pid")).trim().toLong()
            assertTrue(ProcessHandle.of(pid).map { !it.isAlive }.orElse(true), "FFmpeg process must exit on cancellation")
            assertEquals(3, fallback.calls)
            assertTrue(Files.notExists(request.output))
            Files.list(folder).use { paths ->
                assertTrue(paths.noneMatch { it.fileName.toString().startsWith(".ffmpeg-export-") })
            }
        }
    }

    @Test
    fun CC_EXPORT_08_balancedVolumeEvaluatesMoreThanTwoHundredPointsInFFmpeg() {
        val config = Config.fromEnv()
        val rate = 48_000
        val fps = 30
        val keys = List(256) { i -> i.toLong() to (0.25 + 0.15 * (i % 5)) }
        val gain = volumeExpression(keys, 1.0, fps)
        var depth = 0
        var maxDepth = 0
        for (c in gain) {
            if (c == '(') maxDepth = maxOf(maxDepth, ++depth)
            if (c == ')') depth--
        }
        assertTrue(maxDepth < 24, "The volume expression must fit FFmpeg's parser depth, got $maxDepth")
        val rendered = fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-f", "lavfi",
            "-i", "aevalsrc=0.5:s=$rate:d=8.6", "-af",
            "asetnsamples=n=48:p=0,volume='$gain':eval=frame", "-f", "f32le", "-")
        val samples = ByteBuffer.wrap(rendered).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        keys.zipWithNext().forEachIndexed { index, (a, b) ->
            val start = a.first * rate / fps
            val end = b.first * rate / fps
            val midpoint = ((start + end) / 2).toInt()
            val expected = (a.second + b.second) / 4
            assertTrue(abs(samples[midpoint] - expected) < 0.012, "Volume segment $index: expected $expected, got ${samples[midpoint]}")
        }
        assertTrue(abs(samples[8 * rate + rate / 2] - keys.last().second * 0.5) < 0.001)
        println("${keys.size} volume points measured; FFmpeg expression depth $maxDepth.")
    }

    @Test
    fun CC_EXPORT_08_phoneRotationFullRangeAndVariableFrames() = runBlocking {
        withMedia { folder, config, fixtures ->
            val backend = FfmpegBackend(Fallback(), config.ffmpeg, config.ffprobe)
            val names = setOf("rotated", "full-range", "resampled", "phone", "vfr", "phone-combined")
            val cases = fixtures.cases(folder, names).filterKeys { it in names }
            val diagnostics = folder.resolve("source-probe.log")
            for (request in cases.values) {
                backend.renderFast(request)
            }
            val phone = cases.getValue("phone")
            val source = backend.probeSources(phone, diagnostics).values.single()
            assertEquals("pc", source.range)
            val metadata = fastCommand(config.ffprobe, "-v", "error", "-select_streams", "v:0", "-show_entries",
                "stream_side_data=rotation", "-of", "csv=p=0", phone.output.toString()).decodeToString()
            assertTrue(metadata.isBlank(), "The displayed orientation belongs in pixels. Found $metadata")
            val (w, h) = phone.project.format.size(phone.shortSide)
            val video = videoInfo(config, phone.output)
            assertEquals(w.toString(), video["width"])
            assertEquals(h.toString(), video["height"])
            assertEquals("tv", video["color_range"])
            val corners = listOf(w / 4 to h / 4, w * 3 / 4 to h / 4, w / 4 to h * 3 / 4, w * 3 / 4 to h * 3 / 4)
            val observed = corners.map { (x, y) -> lumaAt(config, phone.output, x, y, 1).single() }
            assertTrue(observed.zip(listOf(16, 16, 235, 126)).all { (measured, expected) -> abs(measured - expected) <= 3 },
                "Clockwise rotation and limited-range luma: $observed")

            val vfr = cases.getValue("vfr")
            val expected = listOf(27, 28, 28, 30, 31, 32).map { (16 + 219.0 * (16 + 4 * it) / 255).roundToInt() }
            val actual = lumaAt(config, vfr.output, w / 2, h / 2, expected.size)
            assertEquals(expected.size, actual.size)
            assertTrue(actual.zip(expected).all { (measured, target) -> abs(measured - target) <= 1 },
                "Timestamp sample luma at the VFR gap: expected $expected, got $actual")
            println("Phone luma after rotation and range conversion: $observed. VFR luma at the source gap: $actual.")
            val combined = cases.getValue("phone-combined").output
            assertEquals("1280", videoInfo(config, combined)["height"])
            assertNotNull(audioInfo(config, combined))
        }
    }

    /** The frames that are not the same in the two files. */
    private fun apart(config: Config, a: Path, b: Path): List<Int> {
        fun frames(f: Path) = String(fastCommand(config.ffmpeg, "-v", "error", "-i", f.toString(), "-map", "0:v", "-f", "framemd5", "-")).lines().filter { !it.startsWith("#") }
        return frames(a).zip(frames(b)).withIndex().filter { (_, x) -> x.first != x.second }.map { it.index }
    }

    private fun lumaAt(config: Config, movie: Path, x: Int, y: Int, count: Int): List<Int> =
        fastCommand(config.ffmpeg, "-nostdin", "-v", "error", "-threads", "2", "-i", movie.toString(),
            "-vf", "crop=2:2:$x:$y", "-frames:v", count.toString(), "-threads", "1",
            "-pix_fmt", "yuv420p", "-f", "rawvideo", "-").asList().chunked(6).map { it[0].toInt() and 255 }

    private class Fallback : EditingBackend {
        override val kind = "comparison-fallback"
        var calls = 0
        override suspend fun status() = BackendStatus(kind, true, "Ready")
        override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult {
            calls++
            return RenderResult(listOf("Written by fallback"))
        }
    }

    private suspend fun withMedia(block: suspend (Path, Config, FastExportFixtures) -> Unit) {
        val folder = Files.createTempDirectory("clapchat-ffmpeg-test-")
        val config = Config.fromEnv()
        try {
            FastExportFixtures(config, folder, side = 480).use { block(folder, config, it) }
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}
