package app.clapchat.server

import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.CreateUpload
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.Easing
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.AudioFadeEffect
import app.clapchat.shared.model.CaptionPreset
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.FadeEffect
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.TextItem
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.VideoFx
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.math.abs
import kotlin.test.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Real renders through a real editing backend, checked with ffprobe and by reading pixels of the result.
 * Runs only with CLAPCHAT_E2E=1 and the backend settings in the environment (see docs/TESTING.md):
 * CLAPCHAT_MEDIA_DIR must be a folder the backend sees at OPENCHATCUT_MEDIA_DIR.
 */
class EndToEndTest {
    private class Run(val api: ClapchatClient, val work: Path)

    private fun withBackend(block: suspend Run.() -> Unit) {
        assumeTrue(System.getenv("CLAPCHAT_E2E") == "1", "set CLAPCHAT_E2E=1 and the backend settings to run it")
        val env = Config.fromEnv()
        val data = Files.createTempDirectory("clapchat-e2e")
        val config = env.copy(dataDir = data)
        val services = Services(config, "e2e")
        val work = Files.createTempDirectory("clapchat-e2e-src")
        try {
            // A real server on a free port: a render takes longer than the test harness's time limit.
            val server = embeddedServer(Netty, port = 0) { clapchat(services) }.start(wait = false)
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            runBlocking {
                val api = ClapchatClient("http://127.0.0.1:$port", "e2e") { cfg -> HttpClient(CIO) { cfg(this) } }
                Run(api, work).block()
            }
            server.stop(500, 1000)
        } finally {
            work.toFile().deleteRecursively()
            deleteOwnMedia(data.resolve("assets"), config.mediaDir)
            // The backend project it created is printed so the run can clean it up.
            Files.list(data.resolve("backend")).use { s -> s.forEach { println("backend link: ${it.fileName} ${Files.readString(it)}") } }
            data.toFile().deleteRecursively()
        }
    }

    private suspend fun Run.upload(f: Path, mime: String = "video/mp4"): AssetRef {
        val bytes = f.readBytes()
        val id = "e2e-${System.nanoTime()}"
        val up = api.createUpload(CreateUpload(id, f.fileName.toString(), bytes.size.toLong(), mime))
        api.uploadChunk(up.id, 0, bytes)
        var a = api.asset(id)
        while (a.state != AssetState.Ready) { check(a.state != AssetState.Failed) { a.error ?: "failed" }; delay(300); a = api.asset(id) }
        return AssetRef(a.id, a.name, a.kind, a.durationUs, a.width, a.height, a.hasAudio)
    }

    /** Exports [p] and returns the MP4, failing with the server's message when the export fails. */
    private suspend fun Run.export(p: Project, name: String, req: ExportRequest = ExportRequest()): Path {
        var job = api.startExport(p.id, req)
        val started = System.currentTimeMillis()
        while (job.state != ExportState.Done && job.state != ExportState.Failed) {
            delay(1000); job = api.export(job.id)
            println("export ${job.state} ${"%.0f".format(job.progress * 100)}% ${job.message}")
        }
        assertEquals(ExportState.Done, job.state, job.error?.message)
        println("Export took ${(System.currentTimeMillis() - started) / 1000} s, warnings: ${job.warnings}")
        val out = System.getenv("CLAPCHAT_E2E_OUTPUT")?.let { Path(it).resolve("$name.mp4") } ?: work.resolve("$name.mp4")
        val bytes = java.io.ByteArrayOutputStream()
        api.downloadExport(job.id, { b, n -> bytes.write(b, 0, n) })
        out.writeBytes(bytes.toByteArray())
        return out
    }

    private fun probe(f: Path): String {
        val probe = ProcessBuilder("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,width,height,bit_rate:format=duration,size", "-of", "compact", f.toString())
            .redirectErrorStream(true).start()
        return probe.inputStream.bufferedReader().readText().also { probe.waitFor(30, TimeUnit.SECONDS); println(it) }
    }

    /** The colour at a point of the frame shown at [seconds], as (r, g, b), averaged over a small square. */
    private fun pixel(f: Path, seconds: Double, x: Double, y: Double): Triple<Int, Int, Int> {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "crop=9:9:iw*$x-4:ih*$y-4,scale=1:1:flags=area", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(30, TimeUnit.SECONDS)
        check(b.size >= 3) { "no frame at $seconds s" }
        return Triple(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF, b[2].toInt() and 0xFF)
    }

    /** How white the whitest pixel along a thin row at height [y] is: its smallest channel, 0..255. */
    private fun whitestInRow(f: Path, seconds: Double, y: Double): Int {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "crop=iw:3:0:ih*$y-1", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(30, TimeUnit.SECONDS)
        check(b.size >= 3) { "no frame at $seconds s" }
        return (0 until b.size / 3).maxOf { i -> minOf(b[3 * i].toInt() and 0xFF, b[3 * i + 1].toInt() and 0xFF, b[3 * i + 2].toInt() and 0xFF) }
    }

    /** A clip whose left half is [left] and right half [right], with a tone. */
    private fun halves(dir: Path, name: String, left: String, right: String, seconds: Int, size: String = "1920x1080"): Path {
        val f = dir.resolve(name)
        val (w, h) = size.split('x').map { it.toInt() }
        ffmpeg("-f", "lavfi", "-i", "color=c=$left:s=${size}:r=30:d=$seconds", "-f", "lavfi", "-i", "color=c=$right:s=${w / 2}x$h:r=30:d=$seconds",
            "-f", "lavfi", "-i", "sine=frequency=330:duration=$seconds",
            "-filter_complex", "[0][1]overlay=x=W/2:y=0", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", f.toString())
        return f
    }

    /** The frame at [seconds], scaled down to [w]×[h], as rgb24. */
    private fun frame(f: Path, seconds: Double, w: Int, h: Int): ByteArray {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "scale=$w:$h:flags=area", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        return p.inputStream.readBytes().also { p.waitFor(30, TimeUnit.SECONDS); check(it.size == w * h * 3) { "no frame at $seconds s" } }
    }

    /**
     * A person cut out with nothing behind them, as an overlay over a magenta clip: where their background was, the
     * magenta clip must show through. With an opaque overlay every pixel of its rectangle would be the portrait's.
     */
    @Test fun CC_AI_02_aCutOutPersonExportsOverTheClipBelow() = withBackend {
        val magenta = upload(halves(work, "magenta.mp4", "magenta", "magenta", 3, "1080x1920"))
        val portrait = work.resolve("person.mp4")
        ffmpeg("-loop", "1", "-i", java.io.File(javaClass.getResource("/person.jpg")!!.toURI()).path, "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
            "-filter_complex", "[0]scale=720:900,zoompan=z='1+0.002*on':d=1:s=720x900:fps=30[v]", "-map", "[v]", "-map", "1",
            "-t", "3", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", portrait.toString())
        val person = upload(portrait)

        var p = Project(id = "e2ecut${System.currentTimeMillis()}", name = "Cut out", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(magenta))
        p = TimelineOps.addOverlay(p, person, 0)
        // Full size in the middle rather than the small corner a new overlay starts in.
        p = TimelineOps.updateOverlay(p, TimelineOps.overlays(p).single().id) { it.copy(transform = Transform()) }
        val o = TimelineOps.overlays(p).single()
        p = api.save(p)
        val req = ToolRequest(ToolKind.RemoveBackground, clipId = o.id, fix = PictureFix(backdrop = Backdrop.Clear))
        var job = api.startTool(p.id, req)
        while (job.state != ToolState.Done && job.state != ToolState.Failed) { delay(1000); job = api.tool(job.id) }
        assertEquals(ToolState.Done, job.state, job.error?.message)
        p = api.save(TimelineOps.applyTool(p, req, job.result!!))
        assertEquals(Backdrop.Clear, PictureFixes.fixOf(p, o.id).backdrop)

        val out = export(p, "cut-out")
        val (w, h) = 108 to 192
        val px = frame(out, 1.5, w, h)
        fun isMagenta(i: Int) = (px[3 * i].toInt() and 0xFF) > 170 && (px[3 * i + 1].toInt() and 0xFF) < 90 && (px[3 * i + 2].toInt() and 0xFF) > 170
        val cut = (0 until w * h).filter { !isMagenta(it) }
        assertTrue(cut.size > w * h / 20, "the person is missing: ${cut.size} pixels")
        val xs = cut.map { it % w }; val ys = cut.map { it / w }
        val (x0, x1, y0, y1) = listOf(xs.min(), xs.max(), ys.min(), ys.max())
        val box = (x1 - x0 + 1) * (y1 - y0 + 1)
        println("cut-out box ${x0}..$x1 x ${y0}..$y1, filled ${cut.size} of $box")
        // A head and shoulders fill well under all of their box; an opaque rectangle fills all of it.
        assertTrue(cut.size < box * 0.8, "the background is not transparent: ${cut.size} of $box")
        // Above the shoulders, beside the head, the clip below shows.
        assertTrue(isMagenta((y0 + 2) * w + x0 + 1) && isMagenta((y0 + 2) * w + x1 - 1), "the top corners of the overlay are not see-through")
    }

    /**
     * The same shaky clip twice in a row, the second one stabilized: in the export the second half must move far less
     * from frame to frame than the first. Measured on the middle of the picture, away from any bars.
     */
    @Test fun CC_AI_07_aStabilizedClipExportsSteady() = withBackend {
        val shaky = upload(shakyClip(work, "shaky.mp4", 3))
        var p = Project(id = "e2estab${System.currentTimeMillis()}", name = "Stabilize", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(shaky, shaky))
        TimelineOps.clips(p).forEach { p = TimelineOps.trimClip(p, it.id, 500_000, 2_500_000) }
        val second = TimelineOps.clips(p)[1]
        p = api.save(p)
        val req = ToolRequest(ToolKind.Stabilize, clipId = second.id, fix = PictureFix(stabilize = StabilizeLevel.Strong))
        var job = api.startTool(p.id, req)
        while (job.state != ToolState.Done && job.state != ToolState.Failed) { delay(1000); job = api.tool(job.id) }
        assertEquals(ToolState.Done, job.state, job.error?.message)
        p = api.save(TimelineOps.applyTool(p, req, job.result!!))

        val out = export(p, "stabilized")
        probe(out)
        val (w, h) = 80 to 100
        fun shake(from: Double) = shiftPerFrame(grayFrames(out, w, h, before = "crop=iw*0.6:ih*0.4", from = from, seconds = 1.6), w, h)
        val before = shake(0.2)
        val after = shake(2.2)
        println("shake in the export: $before px a frame as shot, $after stabilized")
        assertTrue(before > 2, "the first clip shakes in the export ($before px a frame)")
        assertTrue(after < before * 0.25, "the stabilized clip still shakes: $before px a frame as shot, $after stabilized")
    }

    @Test fun threeClipsToVertical1080p() = withBackend {
        val refs = listOf(
            upload(testClip(work, "one.mp4", 4, "1920x1080")),
            upload(testClip(work, "two.mp4", 3, "1080x1920")),
            upload(testClip(work, "three.mp4", 3, "1280x720")),
        )
        var p = Project(id = "e2e${System.currentTimeMillis()}", name = "End to end", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, refs)
        val c = TimelineOps.clips(p)
        p = TimelineOps.trimClip(p, c[0].id, 500_000, 3_500_000)        // 3 s
        p = TimelineOps.setSpeed(p, c[1].id, 2.0)                       // 1.5 s
        p = TimelineOps.setVolume(p, c[2].id, 0.5)                      // 3 s
        p = TimelineOps.setTransition(p, c[0].id, TransitionKind.Crossfade, 400_000)
        p = TimelineOps.addText(p, "Clapchat", 0)
        val expectedUs = TimelineOps.totalDurationUs(p)
        p = api.save(p)

        val info = probe(export(p, "three-clips"))
        assertTrue("codec_name=h264|codec_type=video|width=1080|height=1920" in info, info)
        assertTrue("codec_type=audio" in info, info)
        val duration = Regex("duration=([0-9.]+)").find(info)!!.groupValues[1].toDouble()
        assertEquals(expectedUs / 1e6, duration, 0.1)
    }

    /** Every frame of [f] scaled down to [w]×[h] rgb24, in order. */
    private fun allFrames(f: Path, w: Int, h: Int): List<ByteArray> {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-i", f.toString(), "-fps_mode", "passthrough", "-vf", "scale=$w:$h:flags=area", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(60, TimeUnit.SECONDS)
        return (0 until b.size / (w * h * 3)).map { b.copyOfRange(it * w * h * 3, (it + 1) * w * h * 3) }
    }

    private fun ByteArray.rgb(x: Int, y: Int, w: Int) = (0..2).map { this[(y * w + x) * 3 + it].toInt() and 0xFF }

    /**
     * Two clips of one colour each, one zoomed and one cropped, dissolve: in every frame of the window the corners hold
     * the same blend as the middle (never black), going evenly from one colour to the other, and the length stays.
     */
    @Test fun CC_OVER_10_zoomedAndCroppedClipsDissolveIntoEachOtherEdgeToEdge() = withBackend {
        val red = upload(halves(work, "fade-red.mp4", "0xC03030", "0xC03030", 3, "1080x1440"))
        val blue = upload(halves(work, "fade-blue.mp4", "0x3030C0", "0x3030C0", 3))
        var p = Project(id = "e2efade${System.currentTimeMillis()}", name = "Dissolve", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(red, blue))
        val (a, b) = TimelineOps.clips(p).map { it.id }
        p = TimelineOps.trimClip(p, a, 500_000, 1_500_000); p = TimelineOps.trimClip(p, b, 1_000_000, 2_000_000)
        p = TimelineOps.setTransform(p, a) { it.copy(scale = 1.3) }
        p = p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.map { if (it is Clip && it.id == b) it.copy(crop = Crop(0.1, 0.1, 0.6, 0.9)) else it }) })
        p = TimelineOps.setTransition(p, a, TransitionKind.Crossfade, 400_000)
        p = api.save(p)
        val out = export(p, "dissolve")
        val seconds = Regex("duration=([0-9.]+)").find(probe(out))!!.groupValues[1].toDouble()
        assertEquals(TimelineOps.totalDurationUs(p) / 1e6, seconds, 0.05)

        val (w, h) = 18 to 32
        val frames = allFrames(out, w, h)
        assertEquals(60, frames.size)
        val before = frames[20].rgb(w / 2, h / 2, w); val after = frames[40].rgb(w / 2, h / 2, w)
        println("dissolve reds in the middle: ${frames.subList(22, 38).map { it.rgb(w / 2, h / 2, w)[0] }}, top left: ${frames.subList(22, 38).map { it.rgb(0, 0, w)[0] }}")
        frames.forEachIndexed { i, f ->
            val mix = ((i - 24 + 0.5) / 12).coerceIn(0.0, 1.0)
            for ((x, y) in listOf(w / 2 to h / 2, 0 to 0, w - 1 to 0, 0 to h - 1, w - 1 to h - 1)) {
                val want = (0..2).map { c -> before[c] + (after[c] - before[c]) * mix }
                val got = f.rgb(x, y, w)
                assertTrue((0..2).all { abs(got[it] - want[it]) <= 12 }, "frame $i at $x,$y: $got, expected $want")
            }
        }
    }

    /** Short 3:4 clips in a 9:16 video, each zoomed its own way, all dissolving: the picture always fills the frame. */
    @Test fun CC_OVER_10_shortZoomedClipsDissolveOneAfterTheOther() = withBackend {
        val sources = listOf("testsrc2=s=1080x1440:r=30:d=2", "mandelbrot=s=1080x1440:r=30:start_scale=0.6:end_scale=0.05:end_pts=60",
            "gradients=s=1080x1440:r=30:d=2:c0=0xE0A458:c1=0x3A6EA5:c2=0x6BBF59:n=3:speed=0.05", "smptehdbars=s=1080x1440:r=30:d=2")
        val refs = sources.mapIndexed { i, s ->
            val f = work.resolve("short-$i.mp4")
            // Lifted off black, so that black in the export can only be a missing picture.
            ffmpeg("-f", "lavfi", "-i", s, "-f", "lavfi", "-i", "sine=frequency=${300 + 150 * i}:duration=2", "-t", "2",
                "-vf", "colorlevels=romin=0.25:gomin=0.25:bomin=0.25", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", f.toString())
            upload(f)
        }
        var p = Project(id = "e2eshort${System.currentTimeMillis()}", name = "Short dissolves", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, refs)
        TimelineOps.clips(p).forEachIndexed { i, c ->
            p = TimelineOps.trimClip(p, c.id, 680_000, 1_320_000)
            p = TimelineOps.setTransform(p, c.id) { it.copy(scale = 1.1 + 0.15 * i) }
        }
        p = TimelineOps.setKeyframes(p, TimelineOps.clips(p)[1].id, AnimatedProperty.Scale, listOf(Keyframe(0, 1.0, Easing.EaseInOut), Keyframe(640_000, 1.6, Easing.Linear)))
        TimelineOps.clips(p).dropLast(1).forEach { p = TimelineOps.setTransition(p, it.id, TransitionKind.Crossfade, 300_000) }
        p = api.save(p)
        val out = export(p, "short-dissolves")
        probe(out)
        val (w, h) = 36 to 64
        val frames = allFrames(out, w, h)
        assertEquals(TimelineOps.totalDurationUs(p) * 30 / 1e6, frames.size.toDouble(), 1.0)
        val darkest = frames.map { f -> (0 until w * h).minOf { i -> f.rgb(i % w, i / w, w).max() } }
        println("darkest spot of each frame: $darkest")
        assertTrue(darkest.min() > 40, "black shows: $darkest")
    }

    /** Above the main track the blurred canvas is a copy of the clip: it must look like OpenChatCut's own, and never go black. */
    @Test fun CC_OVER_10_blurredCanvasesDissolveAndLookTheSameOnBothTracks() = withBackend {
        val refs = listOf("0xC08040" to "0x40A0C0", "0x50B060" to "0xB05090").mapIndexed { i, (l, r) -> upload(halves(work, "canvas-$i.mp4", l, r, 3, "1280x720")) }
        var cut = Project(id = "e2ecanvas${System.currentTimeMillis()}", name = "Canvases", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        cut = TimelineOps.addMedia(cut, refs)
        TimelineOps.clips(cut).forEach { cut = TimelineOps.trimClip(cut, it.id, 1_000_000, 2_000_000) }
        cut = cut.copy(tracks = cut.tracks.map { t -> t.copy(items = t.items.map { if (it is Clip) it.copy(blurFill = 50) else it }) })
        val fade = TimelineOps.setTransition(cut.copy(id = cut.id + "f"), TimelineOps.clips(cut)[0].id, TransitionKind.Crossfade, 400_000)
        val (w, h) = 18 to 32
        val plain = allFrames(export(api.save(cut), "canvas-cut"), w, h); val mixed = allFrames(export(api.save(fade), "canvas-dissolve"), w, h)
        assertEquals(plain.size, mixed.size)
        fun worst(i: Int) = (0 until w * h * 3).maxOf { abs((plain[i][it].toInt() and 0xFF) - (mixed[i][it].toInt() and 0xFF)) }
        println("canvas, biggest difference from OpenChatCut's own: first clip ${worst(12)}, second clip ${worst(48)}; second clip column ${(0 until h step 3).map { plain[48].rgb(3, it, w) to mixed[48].rgb(3, it, w) }}")
        assertTrue(worst(12) <= 6 && worst(48) <= 12, "the canvas changes look: ${worst(12)}, ${worst(48)}")
        for (i in 24 until 36) for (y in 0 until h) for (x in 0 until w) assertTrue(mixed[i].rgb(x, y, w).max() > 40, "black at $x,$y in frame $i")
    }

    @Test fun CC_EXPORT_03_portrait4KPreservesSinglePixelDetail() = withBackend {
        val format = AspectFormat.Portrait
        val preset = ExportPreset.FourK.request
        val (width, height) = format.size(preset.shortSide)
        val source = work.resolve("single-pixel-stripes.mp4")
        ffmpeg("-f", "lavfi", "-i", "nullsrc=size=${width}x$height:rate=30",
            "-vf", "geq=lum='if(lt(Y,H/2),32+192*mod(X,2),32+192*mod(Y,2))':cb=128:cr=128,loop=loop=29:size=1:start=0",
            "-frames:v", "30", "-c:v", "libx264", "-threads", "2", "-preset", "ultrafast", "-crf", "12", "-pix_fmt", "yuv420p", source.toString())
        val project = Project(id = "e2e4k${System.nanoTime()}", name = "4K detail", createdAt = 0, updatedAt = 0, format = format)
        val saved = api.save(TimelineOps.addMedia(project, listOf(upload(source))))
        val out = export(saved, "portrait-4k", preset)
        val info = probe(out)
        assertTrue("codec_name=h264|codec_type=video|width=2160|height=3840" in info, info)

        for (verticalLines in listOf(true, false)) {
            val original = stripeContrast(source, verticalLines)
            val rendered = stripeContrast(out, verticalLines)
            val axis = if (verticalLines) "vertical" else "horizontal"
            assertTrue(original > 150, "$axis source contrast: $original")
            assertTrue(rendered >= original * 0.65, "$axis single-pixel contrast: $rendered of $original")
        }
    }

    /** Letters, a blurred background, a blur and a zoom keep their size and place: 4K is the same video with more pixels. */
    @Test fun CC_EXPORT_03_a4KExportLooksLikeThe1080pOne() = withBackend {
        val source = work.resolve("shapes.mp4")
        ffmpeg("-f", "lavfi", "-i", "testsrc2=s=3840x2160:r=30:d=2", "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", source.toString())
        var p = Project(id = "e2elook${System.nanoTime()}", name = "4K look", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(upload(source)))
        p = p.copy(tracks = p.tracks.map { t -> t.copy(items = t.items.map { if (it is Clip) it.copy(blurFill = 50) else it }) })
        p = TimelineOps.addText(p, "Same look", 0) { "t" }
        // Without a box it wraps at a margin of its own: a long one shows whether the lines break at the same words.
        p = TimelineOps.addText(p, "A long line that has to break where it breaks in the smaller video, word by word", 0) { "long" }
        p = TimelineOps.updateText(p, "long") { it.copy(durationUs = 2_000_000, transform = it.transform.copy(y = 0.82), style = it.style.copy(size = 0.03, background = null)) }
        p = TimelineOps.updateText(p, "t") { it.copy(durationUs = 2_000_000, style = it.style.copy(fontFamily = "Anton", size = 0.07, background = "#000000B3")) }
        p = TimelineOps.addFx(p, VideoFx.Blur, 1_000_000, 1_000_000) { "fx" }
        p = api.save(p)
        val hd = export(p, "look-1080"); val uhd = export(p, "look-4k", ExportPreset.FourK.request)
        for (at in listOf(0.5, 1.5)) {
            val a = frame(hd, at, 540, 960); val b = frame(uhd, at, 540, 960)
            val diffs = a.indices.map { abs((a[it].toInt() and 0xFF) - (b[it].toInt() and 0xFF)) }.sorted()
            println("4K against 1080p at $at s: mean ${diffs.average()}, 99th percentile ${diffs[diffs.size * 99 / 100]}")
            assertTrue(diffs.average() < 3.0, "at $at s the pictures differ by ${diffs.average()}")
        }
    }

    /** The finished video shows each picture and sounds each beep where the speed curve puts them. */
    @Test fun CC_EDIT_05_aSpeedCurveExportsInStep() = withBackend {
        val source = work.resolve("clock.mp4").also { ClockVideo.clock(it) }
        var p = Project(id = "e2ecurve${System.nanoTime()}", name = "Speed curve", createdAt = 0, updatedAt = 0, format = AspectFormat.Landscape)
        p = TimelineOps.addMedia(p, listOf(upload(source)))
        val id = TimelineOps.clips(p).single().id
        p = api.save(TimelineOps.setSpeedCurve(p, id, SpeedPreset.Montage.curve(0, 8_000_000)))
        val out = export(p, "speed-curve")
        ClockVideo.assertFollows(TimelineOps.clips(p).single(), out, picture = true, sound = true, rendered = true)
    }

    /** A 1080p intermediate averages each pair of stripes, eliminating their alternating luma. */
    private fun stripeContrast(file: Path, verticalLines: Boolean): Double {
        val size = 128
        val row = if (verticalLines) "ih/4" else "3*ih/4"
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "0.5", "-i", file.toString(), "-frames:v", "1",
            "-vf", "crop=$size:$size:iw/2:$row", "-f", "rawvideo", "-pix_fmt", "gray", "-threads", "1", "-").start()
        val pixels = p.inputStream.readBytes()
        check(p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0 && pixels.size == size * size) { "Cannot read stripes from $file" }
        val alternatingSum = pixels.indices.sumOf { i ->
            val axis = if (verticalLines) i % size else i / size
            val luma = pixels[i].toInt() and 0xFF
            if (axis % 2 == 0) luma else -luma
        }
        return abs(alternatingSum) / (pixels.size / 2.0)
    }

    /** A 3:4 source in a 3:4 project fills the frame to its edges with nothing cut. */
    @Test fun CC_CANVAS_01_threeFourExportsWholeAt1080x1440() = withBackend {
        val f = work.resolve("sides.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=green:size=1440x1920:rate=30:duration=2",
            "-vf", "drawbox=x=0:w=144:h=ih:c=red:t=fill,drawbox=x=1296:w=144:h=ih:c=blue:t=fill", "-c:v", "libx264", "-pix_fmt", "yuv420p", f.toString())
        var p = Project(id = "e2e34${System.currentTimeMillis()}", name = "Three four", createdAt = 0, updatedAt = 0, format = AspectFormat.ThreeFour)
        p = api.save(TimelineOps.addMedia(p, listOf(upload(f))))
        val out = export(p, "three-four")
        assertTrue("codec_name=h264|codec_type=video|width=1080|height=1440" in probe(out), probe(out))
        val row = frame(out, 1.0, 50, 3)
        fun dominant(x: Double) = (0..2).maxBy { row[(50 + (x * 50).toInt()) * 3 + it].toInt() and 0xFF }
        assertEquals(listOf(0, 0, 1, 2, 2), listOf(0.02, 0.08, 0.5, 0.92, 0.98).map(::dominant), "red, green and blue where the source has them")
    }

    /**
     * The 0.2 look features render as the app shows them: each check reads the colour where the
     * feature must show and where it must not.
     */
    @Test fun lookFeaturesRenderWhereThePreviewShowsThem() = withBackend {
        val redBlue = upload(halves(work, "redblue.mp4", "red", "blue", 3))          // 0-3 s: crop to the right half
        val green = upload(halves(work, "green.mp4", "0x20C040", "0x20C040", 3))     // 3-6 s: mono filter + overlay
        val yellow = upload(halves(work, "yellow.mp4", "yellow", "yellow", 3, "1280x720")) // 6-9 s: blurred canvas
        val white = upload(halves(work, "white.mp4", "white", "white", 3, "1280x720"))

        var p = Project(id = "e2elook${System.currentTimeMillis()}", name = "Looks", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(redBlue, green, yellow))
        val (c0, c1, c2) = TimelineOps.clips(p)
        p = TimelineOps.updateClip(p, c0.id) { it.copy(crop = Crop(left = 0.5)) }
        p = TimelineOps.setEffect(p, c1.id, FilterEffect(FilterLook.Mono))
        p = TimelineOps.setEffect(p, c1.id, FadeEffect(outUs = 500_000))
        p = TimelineOps.setEffect(p, c1.id, AudioFadeEffect(inUs = 500_000))
        p = TimelineOps.updateClip(p, c2.id) { it.copy(blurFill = 80) }
        p = TimelineOps.addOverlay(p, white, 3_000_000)
        val o = TimelineOps.overlays(p).single()
        p = TimelineOps.updateOverlay(p, o.id) { it.copy(transform = Transform(x = 0.75, y = 0.2, scale = 0.35)) }
        p = TimelineOps.setCaptions(p, listOf(TextItem("cap", "box caption", 6_000_000, 3_000_000)), CaptionPreset.Box.style)
        // A title over the caption: two texts at once must both show, and nothing may move later.
        p = TimelineOps.addText(p, "TITLE", 5_000_000)
        val title = TimelineOps.textItems(p).single()
        p = TimelineOps.updateText(p, title.id) { it.copy(durationUs = 4_000_000, transform = it.transform.copy(y = 0.3), style = it.style.copy(color = "#FFFFFF", size = 0.08)) }
        p = api.save(p)

        val out = export(p, "looks", ExportPreset.Small.request)
        val info = probe(out)
        assertTrue("width=720|height=1280" in info, info)
        val duration = Regex("duration=([0-9.]+)").find(info)!!.groupValues[1].toDouble()
        assertEquals(TimelineOps.totalDurationUs(p) / 1e6, duration, 0.15, "texts must not lengthen the video")
        // The title shows (white letters on the yellow clip's row) while the caption is on screen.
        // Yellow has no blue, so only the letters are white on that row.
        assertTrue(whitestInRow(out, 7.5, 0.3) > 200, "title missing: ${whitestInRow(out, 7.5, 0.3)}")
        fun near(a: Triple<Int, Int, Int>, r: Int, g: Int, b: Int, tol: Int = 60) =
            kotlin.math.abs(a.first - r) < tol && kotlin.math.abs(a.second - g) < tol && kotlin.math.abs(a.third - b) < tol

        // Crop: only the blue half is left, filling the frame edge to edge.
        listOf(0.1, 0.5, 0.9).forEach { x -> val px = pixel(out, 1.0, x, 0.5); assertTrue(near(px, 0, 0, 255), "crop at x=$x: $px") }
        // Mono: the green clip is grey (r ≈ g ≈ b); the white overlay sits top right and nowhere else.
        val grey = pixel(out, 4.0, 0.3, 0.6)
        assertTrue(kotlin.math.abs(grey.first - grey.second) < 25 && kotlin.math.abs(grey.second - grey.third) < 25, "mono: $grey")
        assertTrue(near(pixel(out, 4.0, 0.75, 0.2), 255, 255, 255, 30), "overlay: ${pixel(out, 4.0, 0.75, 0.2)}")
        assertTrue(!near(pixel(out, 4.0, 0.25, 0.2), 255, 255, 255, 30), "overlay leaks: ${pixel(out, 4.0, 0.25, 0.2)}")
        // Fade out: the last frames of the green clip are darker than its middle.
        val mid = pixel(out, 4.0, 0.3, 0.6); val end = pixel(out, 5.9, 0.3, 0.6)
        assertTrue(end.second < mid.second - 40, "fade out: $mid -> $end")
        // Blurred canvas: the yellow clip shows whole in the middle, the blur fills above it with its colours.
        assertTrue(near(pixel(out, 7.5, 0.5, 0.5), 255, 255, 0), "contained clip: ${pixel(out, 7.5, 0.5, 0.5)}")
        val above = pixel(out, 7.5, 0.5, 0.12)
        assertTrue(above.first > 80 && above.second > 80, "blur fill: $above")
        // Caption box: dark box around the caption line, the clip's colour away from it.
        // Left of the first letter, inside the box.
        val box = pixel(out, 7.5, 0.235, TimelineOps.CAPTION_Y)
        assertTrue(box.first < 160 && box.second < 160, "caption box: $box")
    }

    /** The left and right ends of the white letters in the band [y0]..[y1] (fractions of the height), in pixels. */
    private fun inkSpan(f: Path, seconds: Double, y0: Double, y1: Double): Pair<Int, Int> {
        val (w, h) = Regex("width=(\\d+)\\|height=(\\d+)").find(probe(f))!!.destructured.let { (a, b) -> a.toInt() to b.toInt() }
        val top = (h * y0).toInt(); val rows = (h * (y1 - y0)).toInt()
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "crop=$w:$rows:0:$top", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(30, TimeUnit.SECONDS)
        check(b.size >= 3 * w) { "no frame at $seconds s" }
        val inked = (0 until w).filter { x -> (0 until b.size / (3 * w)).any { y -> val i = 3 * (y * w + x); minOf(b[i].toInt() and 0xFF, b[i + 1].toInt() and 0xFF, b[i + 2].toInt() and 0xFF) > 170 } }
        check(inked.isNotEmpty()) { "no letters at $seconds s" }
        return inked.first() to inked.last()
    }

    /** How wide [words] are in ink at [px] pixels, drawn with the app's own font file. */
    private fun expectedInk(fontFile: String, words: String, px: Double): Double {
        val root = generateSequence(Path("").toAbsolutePath()) { it.parent }.first { Files.exists(it.resolve("settings.gradle.kts")) }
        val file = root.resolve("composeApp/src/commonMain/composeResources/font/$fontFile").toFile()
        val font = java.awt.Font.createFont(java.awt.Font.TRUETYPE_FONT, file).deriveFont(px.toFloat())
        val frc = java.awt.font.FontRenderContext(null, true, true)
        return font.createGlyphVector(frc, words).visualBounds.width
    }

    /**
     * Each text renders in its own font: three texts with three faces, one after the other, and the
     * width of the letters in the frame matches the width the app's own font file gives, while the
     * default face would give a clearly different one. Frames are kept with CLAPCHAT_E2E_OUTPUT.
     */
    @Test fun CC_OVER_03_textsRenderInTheirOwnFonts() = withBackend {
        val clip = work.resolve("black.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=0x203040:s=1080x1920:r=30:d=3", "-f", "lavfi", "-i", "sine=frequency=330:duration=3",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", clip.toString())
        var p = Project(id = "e2e${System.currentTimeMillis()}", name = "End to end fonts", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(upload(clip)))
        val words = "Città è"
        val fonts = listOf("Anton" to "anton_regular.ttf", "Unbounded" to "unbounded_regular.ttf", "Pinyon Script" to "pinyon_script_regular.ttf")
        fonts.forEachIndexed { i, (family, _) ->
            p = TimelineOps.addText(p, words, i * 1_000_000L) { "font$i" }
            p = TimelineOps.updateText(p, "font$i") { it.copy(durationUs = 1_000_000, style = it.style.copy(fontFamily = family, size = 0.06, bold = false, color = "#FFFFFF")) }
        }
        p = api.save(p)
        val out = export(p, "fonts")
        val h = 1920.0; val px = 0.06 * h
        val default = expectedInk("montserrat_regular.ttf", words, px)
        fonts.forEachIndexed { i, (family, file) ->
            val at = i + 0.5
            System.getenv("CLAPCHAT_E2E_OUTPUT")?.let { dir -> ffmpeg("-ss", "$at", "-i", out.toString(), "-frames:v", "1", Path(dir).resolve("font-$i.png").toString()) }
            val (l, r) = inkSpan(out, at, 0.45, 0.55)
            val ink = (r - l + 1).toDouble(); val expected = expectedInk(file, words, px)
            println("$family: ink $ink px from $l to $r, font file says $expected, default face $default")
            assertEquals(expected, ink, expected * 0.06, "$family is drawn with its own face")
            assertTrue(kotlin.math.abs(ink - default) > default * 0.12, "$family must not look like the default face")
            assertEquals(1080 / 2.0, (l + r) / 2.0, 1080 * 0.02, "$family centred")
        }
    }

    /** The white run along the row at height [y] of the frame at [seconds]: its left and right ends in pixels, or null. */
    private fun whiteRun(f: Path, seconds: Double, y: Double, w: Int = 1080): Pair<Int, Int>? {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "format=rgb24,crop=iw:2:0:ih*$y", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(30, TimeUnit.SECONDS)
        check(b.size >= 3 * w) { "no frame at $seconds s" }
        val white = (0 until w).filter { x -> minOf(b[3 * x].toInt() and 0xFF, b[3 * x + 1].toInt() and 0xFF, b[3 * x + 2].toInt() and 0xFF) > 200 }
        return white.takeIf { it.isNotEmpty() }?.let { it.first() to it.last() }
    }

    /**
     * Keyframes render as the preview computes them: a white square glides with an ease-in curve and turns to
     * 45 degrees, a text slides down; positions read from the frames match [TimelineOps.transformAt] (the curve's
     * CSS shape, not a quadratic one), the square's chord through its centre grows by √2 once turned.
     */
    @Test fun CC_AI_09_keyframesRenderWhereThePreviewShowsThem() = withBackend {
        val clip = work.resolve("dark.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=0x203040:s=1080x1920:r=30:d=3", "-f", "lavfi", "-i", "sine=frequency=330:duration=3",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", clip.toString())
        val square = work.resolve("square.png")
        ffmpeg("-f", "lavfi", "-i", "color=c=white:s=400x400", "-frames:v", "1", square.toString())
        var p = Project(id = "e2ekf${System.currentTimeMillis()}", name = "End to end keyframes", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(upload(clip)))
        p = TimelineOps.addOverlay(p, upload(square, "image/png"), 0)
        val o = TimelineOps.overlays(p).single()
        p = TimelineOps.updateOverlay(p, o.id) { it.copy(sourceOutUs = it.sourceInUs + 3_000_000, transform = Transform(x = 0.2, y = 0.3, scale = 0.2)) }
        p = TimelineOps.setKeyframes(p, o.id, AnimatedProperty.X, listOf(Keyframe(0, 0.2, Easing.EaseIn), Keyframe(2_000_000, 0.8)))
        p = TimelineOps.setKeyframes(p, o.id, AnimatedProperty.Rotation, listOf(Keyframe(0, 0.0), Keyframe(2_000_000, 45.0)))
        p = TimelineOps.addText(p, "MOVE", 0) { "move" }
        p = TimelineOps.updateText(p, "move") { it.copy(durationUs = 3_000_000, style = it.style.copy(color = "#FFFFFF", size = 0.06)) }
        p = TimelineOps.setKeyframes(p, "move", AnimatedProperty.Y, listOf(Keyframe(0, 0.5), Keyframe(2_000_000, 0.75)))
        p = api.save(p)
        val out = export(p, "keyframes")
        System.getenv("CLAPCHAT_E2E_OUTPUT")?.let { dir -> listOf(0.0, 0.5, 1.0, 1.5, 2.5).forEach { t ->
            ffmpeg("-ss", "$t", "-i", out.toString(), "-frames:v", "1", Path(dir).resolve("keyframes-$t.png").toString()) } }
        val ov = TimelineOps.overlays(p).single()
        // The square's centre follows the eased path; a quadratic ease-in would be 40 px behind at 0.5 s.
        listOf(0.25, 0.5, 1.0, 1.5).forEach { t ->
            val expected = TimelineOps.transformAt(ov.transform, ov.keyframes, (t * 1_000_000).toLong()).x * 1080
            val (l, r) = whiteRun(out, t, 0.3) ?: error("no square at $t s")
            println("square at $t s: centre ${(l + r) / 2.0}, expected $expected")
            assertEquals(expected, (l + r) / 2.0, 14.0, "square centre at $t s")
        }
        // Turned by 45 degrees its chord through the centre is √2 times its side (216 px: 0.2 of the width).
        val (l, r) = whiteRun(out, 2.5, 0.3) ?: error("no square at 2.5 s")
        assertEquals(216 * kotlin.math.sqrt(2.0), (r - l + 1).toDouble(), 216 * 0.08, "turned square")
        // The text moves down: on its path's middle at 1 s, at its end after 2 s, gone from where it started.
        val textAt = { t: Double -> TimelineOps.transformAt(TimelineOps.textItems(p).single().transform, TimelineOps.textItems(p).single().keyframes, (t * 1_000_000).toLong()).y }
        assertTrue(whitestInRow(out, 1.0, textAt(1.0)) > 200, "text at 1 s on y=${textAt(1.0)}")
        assertTrue(whitestInRow(out, 2.5, 0.75) > 200, "text at its end")
        assertTrue(whitestInRow(out, 2.5, 0.5) < 150, "text left its start")
    }

    /** Columns along a thin row at height [y] whose colour passes [pick], as the first and last; null when none. */
    private fun run(f: Path, seconds: Double, y: Double, w: Int = 1080, pick: (Int, Int, Int) -> Boolean): Pair<Int, Int>? {
        val p = ProcessBuilder("ffmpeg", "-v", "error", "-ss", "%.3f".format(seconds), "-i", f.toString(), "-frames:v", "1",
            "-vf", "format=rgb24,crop=iw:2:0:ih*$y", "-f", "rawvideo", "-pix_fmt", "rgb24", "-").start()
        val b = p.inputStream.readBytes(); p.waitFor(30, TimeUnit.SECONDS)
        check(b.size >= 3 * w) { "no frame at $seconds s" }
        val hit = (0 until w).filter { x -> pick(b[3 * x].toInt() and 0xFF, b[3 * x + 1].toInt() and 0xFF, b[3 * x + 2].toInt() and 0xFF) }
        return hit.takeIf { it.isNotEmpty() }?.let { it.first() to it.last() }
    }

    /** The export renderer's camera-shake noise (fbm of a hashed value grid), in 32-bit floats as a GPU runs it. */
    private fun fbm(x: Float, y: Float): Float {
        fun fract(v: Float) = v - kotlin.math.floor(v)
        fun hash(px: Float, py: Float): Float {
            var ax = fract(px * 123.34f); var ay = fract(py * 456.21f)
            val d = ax * (ax + 45.32f) + ay * (ay + 45.32f)
            ax += d; ay += d
            return fract(ax * ay)
        }
        fun noise(px: Float, py: Float): Float {
            val ix = kotlin.math.floor(px); val iy = kotlin.math.floor(py)
            var fx = px - ix; var fy = py - iy
            fx = fx * fx * (3f - 2f * fx); fy = fy * fy * (3f - 2f * fy)
            val a = hash(ix, iy); val b = hash(ix + 1, iy); val c = hash(ix, iy + 1); val d = hash(ix + 1, iy + 1)
            return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fy
        }
        var v = 0f; var amp = 0.5f; var px = x; var py = y
        repeat(4) { v += amp * noise(px, py); px *= 2f; py *= 2f; amp *= 0.5f }
        return v
    }

    /**
     * Stickers and video effects render as the preview draws them: a sticker where it is placed, popping in at its own
     * size curve; a flash whitening the picture by its curve; a shake moving the picture by the export renderer's own
     * noise, on a clock that starts with the effect. Other effects are rendered for a look by eye.
     */
    @Test fun CC_OVER_02_CC_OVER_06_stickersAndEffectsRenderWhereThePreviewShowsThem() = withBackend {
        val clip = work.resolve("bar.mp4")
        ffmpeg("-f", "lavfi", "-i", "color=c=0x808080:s=1080x1920:r=30:d=5,drawbox=x=530:y=0:w=20:h=1920:c=white:t=fill",
            "-f", "lavfi", "-i", "sine=frequency=330:duration=5", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", clip.toString())
        val png = work.resolve("sticker.png")
        ffmpeg("-f", "lavfi", "-i", "color=c=red:s=200x200,format=rgba,pad=300:300:50:50:color=black@0", "-frames:v", "1", png.toString())
        var p = Project(id = "e2efx${System.currentTimeMillis()}", name = "End to end stickers and effects", createdAt = 0, updatedAt = 0, format = AspectFormat.Portrait)
        p = TimelineOps.addMedia(p, listOf(upload(clip)))
        val sticker = upload(png, "image/png")
        p = TimelineOps.addSticker(p, sticker, 0, scale = 0.3) { "still" }
        p = TimelineOps.updateSticker(p, "still") { it.copy(durationUs = 2_000_000, transform = it.transform.copy(x = 0.25, y = 0.25)) }
        p = TimelineOps.addSticker(p, sticker, 2_500_000, scale = 0.3) { "pop" }
        p = TimelineOps.updateSticker(p, "pop") { it.copy(motionIn = StickerMotion.Pop, transform = it.transform.copy(x = 0.75, y = 0.25)) }
        p = TimelineOps.addFx(p, VideoFx.Flash, 0, 600_000) { "flash" }
        p = TimelineOps.updateFx(p, "flash") { it.copy(intensity = 1.0) }
        p = TimelineOps.addFx(p, VideoFx.Shake, 1_000_000, 1_000_000) { "shake" }
        p = TimelineOps.addFx(p, VideoFx.Glitch, 3_000_000, 500_000) { "glitch" }
        p = TimelineOps.addFx(p, VideoFx.Vhs, 3_500_000, 500_000) { "vhs" }
        p = TimelineOps.addFx(p, VideoFx.LightLeak, 4_000_000, 500_000) { "leak" }
        p = TimelineOps.addFx(p, VideoFx.Blur, 4_500_000, 500_000) { "blur" }
        listOf("shake", "glitch", "vhs", "leak", "blur").forEach { id -> p = TimelineOps.updateFx(p, id) { it.copy(intensity = 0.6) } }
        p = api.save(p)
        val out = export(p, "stickers-effects")
        System.getenv("CLAPCHAT_E2E_OUTPUT")?.let { dir -> listOf(0.1, 0.5, 1.2, 1.5, 2.55, 2.7, 3.2, 3.7, 4.2, 4.7).forEach { t ->
            ffmpeg("-ss", "$t", "-i", out.toString(), "-frames:v", "1", Path(dir).resolve("fx-$t.png").toString()) } }
        val red = { r: Int, g: Int, b: Int -> r > 200 && g < 60 && b < 60 }

        // The still sticker: its red square (200 of its 300 px) at a quarter of the frame, 0.3 of its width wide.
        val (l, r) = run(out, 1.0, 0.25, pick = red) ?: error("no sticker")
        assertEquals(270.0, (l + r) / 2.0, 4.0, "sticker centre"); assertEquals(216.0, (r - l + 1).toDouble(), 6.0, "sticker size")
        // The popping one is not there yet on its first frame, then grows past its size along the shared curve.
        assertEquals(null, run(out, 2.505, 0.25, pick = red), "invisible as it starts")
        val pop = TimelineOps.stickers(p).first { it.id == "pop" }
        listOf(2.705, 2.805).forEach { t ->
            val k = app.clapchat.shared.model.StickerMotions.at(pop, ((t - 2.5) * 30).toInt() * 1_000_000L / 30).scale / 0.3
            val (pl, pr) = run(out, t, 0.25, pick = red) ?: error("no sticker at $t")
            println("pop at $t s: ${pr - pl + 1} px, expected ${216 * k}")
            assertEquals(216 * k, (pr - pl + 1).toDouble(), 6.0, "pop size at $t s")
        }

        // The flash: white over the grey by its curve.
        val flash = TimelineOps.fxItems(p).first { it.id == "flash" }
        listOf(0.105, 0.305, 0.705).forEach { t ->
            val a = app.clapchat.shared.model.VideoFxLook.flash(flash, (t * 30).toInt() * 1_000_000L / 30)
            val (g, _, _) = pixel(out, t, 0.25, 0.8)
            println("flash at $t s: $g, expected ${128 + a * 127}")
            assertEquals(128 + a * 127, g.toDouble(), 14.0, "flash at $t s")
        }

        // The shake moves the white bar by the renderer's own noise; its clock starts at 1 s.
        val pass = app.clapchat.shared.model.VideoFxLook.passes(VideoFx.Shake, 0.6).single().params
        listOf(1.205, 1.505, 1.805).forEach { t ->
            val time = ((t * 30).toInt() - 30) / 30f * pass.getValue("speed").toFloat()
            val shakeX = (fbm(time, 0f) - 0.5f) * pass.getValue("strength").toFloat() * 0.05f
            val angle = (fbm(time * 0.5f, time * 0.5f) - 0.5f) * pass.getValue("rotation").toFloat() * 0.1f
            val zoom = pass.getValue("zoom").toFloat() * (1f + kotlin.math.sin(time * 0.5f) * 0.02f * pass.getValue("breathe").toFloat())
            // The bar is where the shader samples the source's middle: (cos a * px) / zoom + 0.5 + shakeX = 0.5.
            val expected = (0.5 - shakeX * zoom / kotlin.math.cos(angle)) * 1080
            val (bl, br) = whiteRun(out, t, 0.5) ?: error("no bar at $t s")
            println("shake at $t s: bar at ${(bl + br) / 2.0}, expected $expected")
            assertEquals(expected, (bl + br) / 2.0, 8.0, "bar at $t s")
        }
        val (bl, br) = whiteRun(out, 2.2, 0.5) ?: error("no bar")
        assertEquals(540.0, (bl + br) / 2.0, 3.0, "still after the shake")
    }
}
