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
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The picture under a finger that drags the timeline, on the phone's own decoder: how many pictures a second reach the
 * surface and how long it ever stands still, for a slow, a brisk and a fast drag across many clips. With
 * `-e scrubBase http://host:port/` the clips come over the network (`transition-0.mp4` … at that address, with ranges);
 * `-e cache off` plays them straight from there and `-e scrubMode off` measures the player without its scrubbing mode.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PreviewScrubTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val main = Handler(Looper.getMainLooper())
    private val frames = HandlerThread("frames").apply { start() }
    private val reader = ImageReader.newInstance(540, 720, ImageFormat.PRIVATE, 4, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
    private val shown = ArrayList<Pair<Long, Long>>()
    private lateinit var video: ExoPlayer
    private lateinit var preview: ExoPreviewPlayer

    init {
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, Handler(frames.looper))
    }

    @After fun release() {
        onMain { preview.release() }
        reader.close()
        frames.quitSafely()
        (0..3).forEach { File(context.cacheDir, "transition-$it.mp4").delete() }
    }

    private fun source(i: Int): String {
        args.getString("scrubBase")?.let { return "${it}transition-$i.mp4" }
        val f = File(context.cacheDir, "transition-$i.mp4")
        if (!f.exists()) InstrumentationRegistry.getInstrumentation().context.assets.open(f.name).use { input -> f.outputStream().use { input.copyTo(it) } }
        return f.toURI().toString()
    }

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        main.post { block(); done.countDown() }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    /** One drag from [fromUs] to [toUs] in [ms], an event every display frame; the pictures shown a second and the longest wait for one. */
    private fun drag(fromUs: Long, toUs: Long, ms: Long): Pair<Double, Long> {
        onMain { preview.pause(); preview.seekTo(fromUs) }
        Thread.sleep(1_200)
        synchronized(shown) { shown.clear() }
        if (args.getString("scrubMode") != "off") onMain { preview.setScrubbing(true) }
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val at = SystemClock.elapsedRealtime() - start
            if (at >= ms) break
            main.post { preview.seekTo(fromUs + (toUs - fromUs) * at / ms) }
            Thread.sleep(16)
        }
        val end = SystemClock.elapsedRealtime()
        val times = synchronized(shown) { shown.map { it.first } }.filter { it <= end }
        onMain { preview.seekTo(toUs); preview.setScrubbing(false) }
        Thread.sleep(1_200)
        return times.size * 1000.0 / ms to (listOf(start) + times + end).zipWithNext { a, b -> b - a }.max()
    }

    @Test fun CC_GEST_07_thePictureFollowsTheFingerAcrossTheClips() {
        val clips = List(24) { Clip("c$it", "a${it % 4}", 200_000, 2_000_000) }
        val project = Project(id = "scrub", name = "Scrub", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, clips)))
        val total = clips.sumOf { it.durationUs }
        onMain {
            video = ExoPlayer.Builder(context, PreviewRenderersFactory(context)).build().also { it.setVideoSurface(reader.surface) }
            video.setVideoFrameMetadataListener { pts, _, _, _ -> synchronized(shown) { shown += SystemClock.elapsedRealtime() to pts } }
            preview = ExoPreviewPlayer(context, video, ExoPlayer.Builder(context).build(), Dispatchers.Main, proxies = if (args.getString("cache") == "off") null else ProxyCache.of(context)).apply {
                setTimeline(project) { MediaSource(source(it.last().digitToInt()), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
            }
        }
        Thread.sleep(3_000)
        val results = listOf(
            "slow 1 s/s" to drag(500_000, 4_500_000, 4_000),
            "brisk 5 s/s" to drag(500_000, 20_500_000, 4_000),
            "fast 20 s/s" to drag(500_000, total - 1_000_000, (total - 1_500_000) / 20_000),
            "fast back" to drag(total - 1_000_000, 500_000, (total - 1_500_000) / 20_000),
        )
        results.forEach { (name, r) -> Log.i(TAG, "$name: %.1f pictures/s, longest wait ${r.second} ms".format(r.first)) }
        // The drag ends on the exact picture: 0.5 s into the first clip, whose source starts at 0.2 s.
        assertEquals(700_000L, synchronized(shown) { shown.last().second })
        results.forEach { (name, r) -> assertTrue(r.first >= 20 && r.second < 200, "$name: $r") }
    }

    private companion object {
        const val TAG = "PreviewTransitions"
    }
}
