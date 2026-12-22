package app.clapchat.server

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.api.ExportState
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Retimed
import app.clapchat.shared.model.SpeedCurve
import app.clapchat.shared.model.SpeedPoint
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A video that tells its own time, and what a file made from it along a curve shows and sounds at every instant. */
object ClockVideo {
    private fun ffmpeg(vararg args: String): ByteArray {
        val p = ProcessBuilder(listOf("ffmpeg", "-y", "-v", "error") + args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val out = p.inputStream.readBytes()
        assertEquals(0, p.waitFor())
        return out
    }

    /** 8 s at 30 fps: the left half's grey says which frame of its second it is, the right half's which second; a beep every half second. */
    fun clock(target: Path) = ffmpeg(
        "-f", "lavfi", "-i", "color=black:s=128x64:r=30:d=8,format=gray,geq=lum='if(lt(X,64),20+7*mod(N,30),20+25*floor(N/30))'",
        "-f", "lavfi", "-i", "sine=f=1000:r=48000:d=8,volume='if(lt(mod(t,0.5),0.04),1,0)':eval=frame",
        "-c:v", "libx264", "-crf", "8", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "192k", target.toString(),
    )

    /** The source frame shown by each frame of [file]. */
    private fun framesOf(file: Path): List<Int> {
        val raw = ffmpeg("-i", file.toString(), "-vf", "scale=2:1:flags=area,format=rgb24", "-f", "rawvideo", "-")
        // Through RGB, so a file that stores its luma in another range reads the same. A drawn grey comes back 2 darker.
        fun drawn(b: Byte) = (b.toInt() and 0xFF) + 2
        return raw.toList().chunked(6).map { px ->
            val inSecond = (drawn(px[1]) - 20) / 7.0; val second = (drawn(px[4]) - 20) / 25.0
            Math.round(second).toInt() * 30 + Math.round(inSecond).toInt()
        }
    }

    /** Starts of the beeps in [file], in µs. */
    private fun beeps(file: Path): List<Long> {
        val pcm = ByteBuffer.wrap(ffmpeg("-i", file.toString(), "-ac", "1", "-ar", "48000", "-f", "s16le", "-")).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val window = 48
        val loud = (0 until pcm.remaining() / window).map { w -> (0 until window).maxOf { abs(pcm.get(w * window + it).toInt()) } }
        val threshold = loud.max() * 0.35
        return loud.indices.filter { i -> loud[i] > threshold && (1..12).all { loud.getOrElse(i - it) { 0 } <= threshold } }.map { it * 1_000L }
    }

    fun assertFollows(r: Retimed, file: Path, picture: Boolean, sound: Boolean, rendered: Boolean = false) {
        if (picture) {
            val shown = framesOf(file)
            val expected = (0 until (r.durationUs * 30 / 1_000_000).toInt()).map { n -> r.sourceAt(n * 1_000_000L / 30) }
            assertTrue(shown.size > expected.size || rendered && shown.size == expected.size, "a frame to spare: ${shown.size} of ${expected.size}")
            val off = expected.indices.filter { n -> 
                // The renderer now and then repeats a picture: OpenChatCut looks up n / 30 s, which can fall just before it.
                val from = expected[if (rendered) maxOf(0, n - 1) else n]
                shown[n] < from * 30 / 1e6 - 1.05 || shown[n] > expected[n] * 30 / 1e6 + 1.05
            }
            assertTrue(off.isEmpty(), "wrong pictures at ${off.take(8).map { Triple(it, shown[it], expected[it] * 30 / 1e6) }}")
        }
        if (sound) {
            val heard = beeps(file)
            val expected = (0 until 16).map { it * 500_000L }.filter { it >= r.sourceInUs && it < r.sourceOutUs - 60_000 }.map { r.localAt(it) }
            val off = expected.map { e -> heard.map { it - e }.minBy { abs(it) } }
            // Never a picture away, and no lean to either side: a window may move 10 ms in the source, more once slowed down.
            assertTrue(off.all { abs(it) < 1_000_000 / 30 } && abs(off.average()) < 8_000, "beeps off by ${off.map { it / 1000 }} ms")
        }
    }
}

/** What the renderer is given for a clip with a speed curve, read back from the file itself. */
class SpeedCurveExportTest {
    private fun export(volumeOff: Boolean, curve: SpeedCurve, inUs: Long = 0, outUs: Long = 8_000_000, extract: Boolean = false, twice: Boolean = false, edit: (Project) -> Project = { it }, check: (Project, FakeBackend, Path) -> Unit) = runBlocking {
        val dir = Files.createTempDirectory("clapchat-curve")
        val backend = FakeBackend(ByteArray(1))
        val services = Services(Config(dataDir = dir, backend = "none"), "t", backend)
        ClockVideo.clock(services.store.mediaDir.resolve("v.mp4"))
        services.store.saveAsset(AssetRecord(Asset(id = "v", name = "v.mp4", kind = MediaKind.Video, size = 1, durationUs = 8_000_000, width = 128, height = 64, hasAudio = true, state = AssetState.Ready), "mp4"))
        var p = TimelineOps.insertClip(Project(id = "p", name = "P", createdAt = 0, updatedAt = 0), AssetRef("v", "v.mp4", MediaKind.Video, 8_000_000, 128, 64, true), sourceInUs = inUs, sourceOutUs = outUs) { "c" }
        p = TimelineOps.setMuted(TimelineOps.setSpeedCurve(p, "c", curve), "c", volumeOff)
        if (extract) p = TimelineOps.extractAudio(p, "c") { "s" }
        services.store.saveProject(edit(p), 0)
        repeat(if (twice) 2 else 1) {
            var job = services.exports.start(services.store.project("p")!!, ExportRequest())
            repeat(600) { if (job.state != ExportState.Done && job.state != ExportState.Failed) { delay(50); job = services.store.export(job.id)!! } }
            assertEquals(ExportState.Done, job.state, job.error?.message)
        }
        check(p, backend, dir)
    }

    @Test fun CC_EDIT_05_theRendererGetsEachPictureAndSoundAtItsInstantOnTheCurve() = export(false, SpeedPreset.Montage.curve(0, 8_000_000)) { p, backend, _ ->
        val given = backend.lastRequest!!
        val c = TimelineOps.clips(given.project).single()
        assertNull(c.speedCurve); assertEquals(1.0, c.speed)
        assertEquals(TimelineOps.totalDurationUs(p), TimelineOps.totalDurationUs(given.project))
        ClockVideo.assertFollows(TimelineOps.clips(p).single(), given.assets.getValue(c.assetId).original, picture = true, sound = true)
    }

    @Test fun CC_EDIT_05_aTrimmedCurveWithVerySlowAndVeryFastPartsStaysInStep() = export(
        false, SpeedCurve(listOf(SpeedPoint(0, 1.0), SpeedPoint(2_000_000, 8.0), SpeedPoint(4_000_000, 0.2), SpeedPoint(6_000_000, 2.0))), inUs = 1_300_000, outUs = 7_100_000,
    ) { p, backend, _ ->
        val c = TimelineOps.clips(backend.lastRequest!!.project).single()
        ClockVideo.assertFollows(TimelineOps.clips(p).single(), backend.lastRequest!!.assets.getValue(c.assetId).original, picture = true, sound = false)
    }

    @Test fun CC_EDIT_05_aMutedClipHasNoSoundAndTheOneTakenOutFollowsTheCurve() = export(false, SpeedPreset.Hero.curve(0, 8_000_000), extract = true) { p, backend, _ ->
        val given = backend.lastRequest!!
        val clip = TimelineOps.clips(given.project).single(); val sound = TimelineOps.sounds(given.project).single()
        assertNotEquals(clip.assetId, sound.assetId)
        assertEquals(false, given.assets.getValue(clip.assetId).asset.hasAudio)
        assertEquals(MediaKind.Audio, given.assets.getValue(sound.assetId).asset.kind)
        assertNull(sound.speedCurve)
        ClockVideo.assertFollows(TimelineOps.sounds(p).single(), given.assets.getValue(sound.assetId).original, picture = false, sound = true)
    }

    @Test fun CC_EDIT_05_CC_OVER_10_aCurvedClipBringsTheFootageItsCrossfadesPlay() {
        fun plain(id: String, inUs: Long) = Clip(id, "v", inUs, inUs + 2_000_000, transitionOut = Transition(TransitionKind.Crossfade, 400_000))
        export(false, SpeedCurve(listOf(SpeedPoint(2_000_000, 0.5), SpeedPoint(6_000_000, 2.0))), inUs = 2_000_000, outUs = 6_000_000, edit = { p ->
            p.copy(tracks = p.tracks.map { t ->
                if (t.id != Project.MAIN_TRACK_ID) t else t.copy(items = listOf(plain("a", 3_000_000)) +
                    TimelineOps.clips(p).single().copy(transitionOut = Transition(TransitionKind.Crossfade, 400_000)) + plain("b", 3_000_000))
            })
        }) { p, backend, _ ->
            val given = backend.lastRequest!!
            val c = TimelineOps.clips(p).single(); val baked = TimelineOps.clips(given.project)[1]
            val asset = given.assets.getValue(baked.assetId)
            assertTrue(baked.sourceInUs in 200_000L..240_000L, "lead ${baked.sourceInUs}")
            assertTrue(asset.asset.durationUs - baked.sourceOutUs in 200_000L..240_000L, "tail ${asset.asset.durationUs - baked.sourceOutUs}")
            assertEquals(c.durationUs, baked.durationUs)
            val whole = c.copy(sourceInUs = Crossfades.lead(c, baked.sourceInUs), sourceOutUs = Crossfades.runOn(c, asset.asset.durationUs - baked.sourceOutUs))
            ClockVideo.assertFollows(whole, asset.original, picture = true, sound = false)
        }
    }

    @Test fun CC_EDIT_05_exportingAgainReusesTheFileAndDeletingTheMediaTakesItAway() = export(true, SpeedPreset.Bullet.curve(0, 8_000_000), twice = true) { _, backend, dir ->
        val store = Store(Config(dataDir = dir, backend = "none"))
        val file = store.curveFiles("v").single()
        assertEquals(file, backend.lastRequest!!.assets.getValue(TimelineOps.clips(backend.lastRequest!!.project).single().assetId).original)
        store.deleteAsset("v")
        assertTrue(!file.exists())
    }
}
