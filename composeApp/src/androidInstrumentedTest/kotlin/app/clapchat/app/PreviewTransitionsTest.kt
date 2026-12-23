package app.clapchat.app

import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SpeedPreset
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The preview on the phone's own decoder, with clips made like the server's proxies (H.264 without B-frames, a
 * keyframe every 0.5 s, AAC sound): how long the picture stops at each cut, whether a clip shows its last frames, and what a jump does to a decoder that has not put
 * out its first picture yet. Frames are counted as they reach the surface.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PreviewTransitionsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val main = Handler(Looper.getMainLooper())
    private val frames = HandlerThread("frames").apply { start() }
    private val reader = ImageReader.newInstance(540, 720, ImageFormat.PRIVATE, 4, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
    private val arrivals = ArrayList<Long>()
    private lateinit var video: ExoPlayer
    private val speeds = PreviewSpeeds()
    private var preview: ExoPreviewPlayer? = null

    init {
        reader.setOnImageAvailableListener({ r ->
            r.acquireLatestImage()?.close()
            synchronized(arrivals) { arrivals += SystemClock.elapsedRealtime() }
        }, Handler(frames.looper))
    }

    @After fun release() {
        onMain { preview?.release() ?: video.release() }
        reader.close()
        frames.quitSafely()
        (0..3).forEach { File(context.cacheDir, "transition-$it.mp4").delete() }
    }

    private fun clipFile(i: Int): String {
        val f = File(context.cacheDir, "transition-$i.mp4")
        if (!f.exists()) InstrumentationRegistry.getInstrumentation().context.assets.open(f.name).use { input -> f.outputStream().use { input.copyTo(it) } }
        return f.toURI().toString()
    }

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        main.post { block(); done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    private fun newVideoPlayer() = ExoPlayer.Builder(context, PreviewRenderersFactory(context, speeds = speeds)).build().also { it.setVideoSurface(reader.surface) }

    /** Plays [clips] (each 1.6 s of source at 2.5x) and returns the longest stop of the picture after the first cut. */
    private fun longestStopMs(clips: List<Clip>): Long {
        val project = Project(id = "cuts", name = "Cuts", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, clips)))
        val timelineMs = clips.sumOf { it.durationUs } / 1000
        onMain {
            video = newVideoPlayer()
            preview = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, speeds = speeds).apply {
                setTimeline(project) { MediaSource(clipFile(it.last().digitToInt()), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
                play()
            }
        }
        Thread.sleep(timelineMs + 2_500)
        val t = synchronized(arrivals) { arrivals.toList() }
        // The first clip's start (the decoder warming up) is not a cut.
        val firstCut = t.first() + clips.first().durationUs / 1000 - 200
        val stops = t.zipWithNext { a, b -> if (a >= firstCut) b - a else 0 }
        Log.i(TAG, "frames=${t.size} stops over 70 ms: ${stops.filter { it > 70 }}")
        assertTrue(t.size > timelineMs * 30 / 1000 / 2, "the picture played: ${t.size} frames")
        return stops.max()
    }

    @Test fun cutsOnProxyKeyframesPlayWithoutTheFreeze() {
        val clips = List(10) { Clip("c$it", "a${it % 4}", 500_000, 2_100_000, speed = 2.5) }
        val stop = longestStopMs(clips)
        // Before: the decoders restarted at every cut and the picture stood still for 330-500 ms each time.
        assertTrue(stop < 120, "longest stop at a cut: $stop ms")
    }

    @Test fun mutedCutsBetweenKeyframesPlayWithoutTheFreeze() {
        val clips = List(10) { Clip("c$it", "a${it % 4}", 350_000, 1_950_000, speed = 2.5, muted = true) }
        val stop = longestStopMs(clips)
        assertTrue(stop < 120, "longest stop at a cut: $stop ms")
    }

    @Test fun everyClipPlaysToItsLastFrameAtACut() {
        // One end per frame of half a second, so every place in the proxy's group of pictures is cut once.
        val holds = playCuts((45..59).map { 15 to it })
        assertTrue(holds.max() < 60, "longest hold at a cut: ${holds.max()} ms")
    }

    /** Cuts on the beat of a song start clips anywhere: with sound on, the picture must not wait for a new decoder. */
    @Test fun cutsBetweenKeyframesPlayOn() {
        val holds = playCuts((16..29).map { it to it + 32 })
        // Before: the decoders restarted at every cut and the picture stood still for 107-148 ms.
        assertTrue(holds.max() < 80, "longest hold at a cut: ${holds.max()} ms")
    }

    /** Plays clips with sound from frame to frame (first, end); each must show its first and last one. Returns the hold at each cut in ms. */
    private fun playCuts(cuts: List<Pair<Int, Int>>): List<Long> {
        val clips = cuts.mapIndexed { i, (first, end) -> Clip("c$i", "a${i % 4}", first * 1_000_000L / 30, end * 1_000_000L / 30) }
        val project = Project(id = "ends", name = "Ends", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, clips)))
        val shown = ArrayList<Pair<Int, Long>>()
        onMain {
            video = newVideoPlayer()
            video.setVideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, _, _ ->
                synchronized(shown) { shown += (presentationTimeUs * 30 / 1e6).roundToInt() to releaseTimeNs / 1_000_000 }
            }
            preview = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, speeds = speeds).apply {
                setTimeline(project) { MediaSource(clipFile(it.last().digitToInt()), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
                play()
            }
        }
        Thread.sleep(clips.sumOf { it.durationUs } / 1000 + 2_500)
        // The frame number falls back where the next clip starts.
        val perClip = ArrayList<ArrayList<Pair<Int, Long>>>()
        synchronized(shown) { shown.toList() }.forEach { f ->
            if (perClip.isEmpty() || f.first < perClip.last().last().first) perClip += ArrayList<Pair<Int, Long>>()
            perClip.last() += f
        }
        val late = perClip.zip(cuts) { clip, (first, _) -> clip.first().first - first }
        val missing = perClip.zip(cuts) { clip, (_, end) -> end - 1 - clip.last().first }
        val holds = perClip.zipWithNext { a, b -> b.first().second - a.last().second }
        Log.i(TAG, "frames shown/expected: ${perClip.zip(cuts) { c, (first, end) -> "${c.size}/${end - first}" }}")
        Log.i(TAG, "first frame shown after the cut's: $late, frames missing at the end: $missing, hold at each cut in ms: $holds")
        assertEquals(cuts.size, perClip.size, "clips played")
        assertEquals(cuts.map { 0 }, missing, "frames missing at the end of each clip")
        assertTrue(late.all { it in 0..4 }, "first frames, counted from each cut: $late")
        return holds
    }

    /** Every picture of a clip with a speed curve comes up when the export shows it, sound on and off. */
    @Test fun CC_EDIT_05_aSpeedCurvePlaysInStepWithTheExport() {
        val failed = ArrayList<String>()
        for (muted in listOf(false, true)) for (preset in listOf(SpeedPreset.Montage, SpeedPreset.Bullet)) {
            val clip = Clip("c", "a0", 0, 2_100_000, muted = muted, speedCurve = preset.curve(0, 2_100_000))
            val project = Project(id = "curve", name = "Curve", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, listOf(clip))))
            val shown = ArrayList<Pair<Long, Long>>()
            onMain {
                preview?.release()
                video = newVideoPlayer()
                video.setVideoFrameMetadataListener { pts, releaseNs, _, _ -> synchronized(shown) { shown += pts to releaseNs / 1000 } }
                preview = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, speeds = speeds).apply {
                    setTimeline(project) { MediaSource(clipFile(0), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
                    play()
                }
            }
            Thread.sleep(clip.durationUs / 1000 + 1_500)
            val seen = synchronized(shown) { shown.toList() }
            // How late each picture is on the curve; the start, common to all, is the median.
            val late = seen.map { (pts, at) -> (at - clip.localAt(pts)) / 1000 }
            val start = late.sorted()[late.size / 2]
            val off = late.map { it - start }
            val stops = seen.zipWithNext { a, b -> (b.second - a.second) / 1000 }
            Log.i(TAG, "curve $preset muted=$muted: ${seen.size} frames, off from the curve ${off.min()}..${off.max()} ms, last ${off.last()} ms, longest stop ${stops.max()} ms")
            if (off.drop(3).any { kotlin.math.abs(it) >= 100 }) failed += "$preset muted=$muted off by $off ms"
        }
        assertTrue(failed.isEmpty(), "$failed")
    }

    /** Stopping anywhere in a slow stretch shows its picture, and play goes on from there. */
    @Test fun CC_EDIT_05_aJumpIntoTheSlowPartOfACurveShowsItsPictureAndPlays() {
        val clip = Clip("c", "a0", 0, 2_100_000, speedCurve = SpeedPreset.Bullet.curve(0, 2_100_000))
        val project = Project(id = "curve", name = "Curve", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, listOf(clip))))
        val shown = java.util.concurrent.atomic.AtomicInteger()
        lateinit var player: ExoPreviewPlayer
        onMain {
            preview?.release()
            video = newVideoPlayer()
            video.setVideoFrameMetadataListener { _, _, _, _ -> shown.incrementAndGet() }
            player = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, speeds = speeds)
            preview = player
            player.setTimeline(project) { MediaSource(clipFile(0), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
        }
        Thread.sleep(1_000)
        val slow = (0..<clip.durationUs step 10_000).filter { clip.speedAt(it) < 0.5 }
        val spots = (1..12).map { slow[slow.size * it / 14] + 3_700 }
        val blank = spots.filter { at ->
            val before = shown.get()
            onMain { player.seekTo(at) }
            Thread.sleep(500)
            shown.get() == before
        }
        assertTrue(blank.isEmpty(), "no picture at $blank")
        val from = spots[2]
        onMain { player.seekTo(from); player.play() }
        Thread.sleep(1_000)
        assertTrue(player.positionUs.value > from + 400_000, "play stands at ${player.positionUs.value} from $from")
    }

    /** Play goes on from anywhere on a curve, also from just before the clip ends and the next one has another speed. */
    @Test fun CC_EDIT_05_playStartsFromEveryPlaceOnACurve() {
        val clips = listOf(Clip("c", "a0", 0, 2_100_000, speedCurve = SpeedPreset.Bullet.curve(0, 2_100_000)), Clip("d", "a1", 0, 2_100_000))
        val project = Project(id = "curve", name = "Curve", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, clips)))
        lateinit var player: ExoPreviewPlayer
        onMain {
            preview?.release()
            video = newVideoPlayer()
            player = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, speeds = speeds)
            preview = player
            player.setTimeline(project) { MediaSource(clipFile(it.last().digitToInt()), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
        }
        Thread.sleep(1_000)
        val still = (0..<clips[0].durationUs step clips[0].durationUs / 40).filter { from ->
            onMain { player.seekTo(from) }
            Thread.sleep(300)
            onMain { player.play() }
            Thread.sleep(700)
            val reached = player.positionUs.value
            onMain { player.pause() }
            reached < from + 200_000
        }
        assertTrue(still.isEmpty(), "play stands still from $still of ${clips[0].durationUs}")
    }

    @Test fun CC_GEST_07_aJumpBeforeTheFirstPictureStartsANewDecoderAndLandsOnTheRightFrame() {
        val shown = ArrayList<Long>()
        onMain {
            video = newVideoPlayer()
            video.setVideoFrameMetadataListener { presentationTimeUs, _, _, _ -> synchronized(shown) { shown += presentationTimeUs } }
            video.setMediaItems((0..3).map { androidx.media3.common.MediaItem.fromUri(clipFile(it)) })
            video.prepare()
        }
        // A drag across the clips, 40 ms of film per event, an event every 8 ms: each clip boundary brings a new decoder
        // and the next event, still in that clip, jumps again before it has shown anything.
        repeat(200) { n ->
            val atMs = n * 40L
            onMain { video.seekTo((atMs / 2_200).toInt() % 4, atMs % 2_200) }
            Thread.sleep(8)
        }
        onMain { video.seekTo(2, 1_400) }
        Thread.sleep(2_000)
        lateinit var renderer: FreshDecoderVideoRenderer
        onMain { renderer = (0 until video.rendererCount).map(video::getRenderer).filterIsInstance<FreshDecoderVideoRenderer>().single() }
        Log.i(TAG, "decoders replaced before their first picture: ${renderer.replacedBeforeFirstPicture}")
        assertTrue(renderer.replacedBeforeFirstPicture > 0, "the drag never caught a decoder before its first picture")
        assertEquals(1_400_000L, synchronized(shown) { shown.last() })
    }

    private companion object {
        const val TAG = "PreviewTransitions"
    }
}
