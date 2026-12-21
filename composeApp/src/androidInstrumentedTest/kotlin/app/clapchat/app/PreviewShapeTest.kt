package app.clapchat.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.app.ui.ClipImages
import app.clapchat.app.ui.Fx
import app.clapchat.app.ui.PreviewStage
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The preview on the phone's screen across clips of different shapes: every clip is one colour with a white square in the
 * middle, and the square must stay a square in every frame the window shows, whichever clip the playhead is on.
 */
@RunWith(AndroidJUnit4::class)
class PreviewShapeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val copies = HandlerThread("copies").apply { start() }
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var player: ExoPreviewPlayer

    /** One look at the window: which clip's picture is on it (its colour) and the square's width over its height. */
    private data class Seen(val atMs: Long, val shape: Int, val ratio: Float)

    @After fun release() {
        instrumentation.runOnMainSync { player.release() }
        scenario.close()
        copies.quitSafely()
        (0..2).forEach { File(context.cacheDir, "shape-$it.mp4").delete() }
        File(context.cacheDir, "shape-3.png").delete()
    }

    private val sizes = listOf(304 to 540, 540 to 720, 720 to 540, 1000 to 500)

    private fun source(i: Int): MediaSource {
        val f = File(context.cacheDir, if (i == PHOTO) "shape-3.png" else "shape-$i.mp4")
        if (i == PHOTO) {
            val (w, h) = sizes[i]
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(b).apply {
                drawColor(Color.rgb(200, 200, 0))
                drawRect(w / 2f - 100, h / 2f - 100, w / 2f + 100, h / 2f + 100, Paint().apply { color = Color.WHITE })
            }
            f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } else instrumentation.context.assets.open(f.name).use { input -> f.outputStream().use { input.copyTo(it) } }
        return MediaSource(f.toURI().toString(), isImage = i == PHOTO, keyframeEveryUs = if (i == PHOTO) 0 else Limits.PROXY_KEYFRAME_US)
    }

    private fun show(clips: List<Clip>) {
        val project = Project(
            id = "shapes", name = "Shapes", createdAt = 0, updatedAt = 0, tracks = listOf(Track("main", TrackKind.Video, clips)),
            assets = sizes.mapIndexed { i, (w, h) -> AssetRef("a$i", "a$i", if (i == PHOTO) MediaKind.Image else MediaKind.Video, 2_200_000, w, h) },
        )
        val sources = sizes.indices.associate { "a$it" to source(it) }
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            player = ExoPreviewPlayer(context)
            player.setTimeline(project, sources::get)
            activity.setContent {
                val at by player.positionUs.collectAsState()
                Box(Modifier.requiredSize(with(LocalDensity.current) { WIDTH.toDp() }, with(LocalDensity.current) { HEIGHT.toDp() })) {
                    PreviewStage(project, at, null, player, ClipImages(), Fx(), { _, _, _ -> }, {}, { _, _, _ -> })
                }
            }
        }
    }

    /** Looks at the window as often as it can for [ms]; [during] runs meanwhile on the main thread. */
    private fun watch(ms: Long, during: () -> Unit): List<Seen> {
        lateinit var activity: ComponentActivity
        scenario.onActivity { activity = it }
        val stage = Rect(0, 0, WIDTH, HEIGHT)
        val content = IntArray(2).also { activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }
        stage.offset(0, content[1])
        val bitmap = Bitmap.createBitmap(WIDTH / 2, HEIGHT / 2, Bitmap.Config.ARGB_8888)
        val seen = ArrayList<Seen>()
        instrumentation.runOnMainSync(during)
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < ms) {
            val done = CountDownLatch(1)
            var result = -1
            val at = SystemClock.elapsedRealtime() - start
            PixelCopy.request(activity.window, stage, bitmap, { result = it; done.countDown() }, Handler(copies.looper))
            assertTrue(done.await(5, TimeUnit.SECONDS))
            if (result == PixelCopy.SUCCESS) look(bitmap, at)?.let { seen += it }
            Thread.sleep(3)
        }
        return seen
    }

    private fun look(b: Bitmap, at: Long): Seen? {
        val cx = b.width / 2; val cy = b.height / 2
        fun white(x: Int, y: Int) = b.getPixel(x, y).let { Color.red(it) > 210 && Color.green(it) > 210 && Color.blue(it) > 160 }
        if (!white(cx, cy)) return null
        val w = (0 until b.width).count { white(it, cy) }
        val h = (0 until b.height).count { white(cx, it) }
        val c = b.getPixel(cx, b.height / 8)
        val r = Color.red(c); val g = Color.green(c); val bl = Color.blue(c)
        val shape = when {
            r > 150 && g > 150 -> PHOTO
            r > 150 -> 0
            g > 110 -> 1
            bl > 110 -> 2
            else -> return null
        }
        return Seen(at, shape, w.toFloat() / h)
    }

    private fun check(seen: List<Seen>, shapes: Set<Int>) {
        val bent = seen.filter { abs(it.ratio - 1) > 0.06f }
        // Looks at the same stretched picture in a row are one moment the user sees.
        val moments = ArrayList<MutableList<Seen>>()
        bent.forEach { b -> moments.lastOrNull()?.takeIf { it.last().ratio == b.ratio && b.atMs - it.last().atMs < 40 }?.add(b) ?: moments.add(mutableListOf(b)) }
        Log.i(TAG, "looks: ${seen.size}, stretched: ${bent.size}, moments: ${moments.size} " +
            moments.joinToString { "${it.first().atMs}ms+${it.last().atMs - it.first().atMs} #${it.first().shape} ${"%.2f".format(it.first().ratio)}" })
        assertEquals(shapes, seen.map { it.shape }.toSet(), "every clip was seen")
        assertEquals(0, moments.size, "moments with a stretched picture")
    }

    private fun play(clips: List<Clip>, shapes: Set<Int>) {
        show(clips)
        Thread.sleep(2_000)
        val seen = watch(clips.sumOf { it.durationUs } / 1000 + 1_000) { player.play() }
        check(seen, shapes)
        // Every cut brings its clip's picture, on time.
        val cuts = seen.zipWithNext().filter { (a, b) -> a.shape != b.shape }.map { it.second.atMs }
        val clipMs = clips.first().durationUs / 1000
        Log.i(TAG, "cuts at: $cuts")
        assertEquals(clips.size - 1, cuts.size, "cuts seen")
        assertTrue(cuts.zipWithNext { a, b -> b - a }.max() < clipMs + 300, "a picture stood still past its clip: $cuts")
    }

    @Test fun cutsOnKeyframesNeverStretchThePicture() =
        play(List(12) { Clip("c$it", "a${it % 3}", 500_000, 1_500_000) }, setOf(0, 1, 2))

    @Test fun fastCutsOnKeyframesNeverStretchThePicture() =
        play(List(18) { Clip("c$it", "a${it % 3}", 500_000, 2_000_000, speed = 2.5) }, setOf(0, 1, 2))

    @Test fun cutsBetweenKeyframesNeverStretchThePicture() =
        play(List(12) { Clip("c$it", "a${it % 3}", 350_000, 1_350_000) }, setOf(0, 1, 2))

    @Test fun photosBetweenClipsNeverStretchThePicture() =
        play(List(12) { Clip("c$it", "a${listOf(0, 3, 2, 3, 1)[it % 5]}", 0, 1_000_000) }, setOf(0, 1, 2, 3))

    @Test fun jumpsBetweenClipsNeverStretchThePicture() {
        val clips = List(9) { Clip("c$it", "a${it % 3}", 0, 2_000_000) }
        show(clips)
        Thread.sleep(2_000)
        val main = Handler(context.mainLooper)
        check(watch(7_000) { repeat(16) { n -> main.postDelayed({ player.seekTo((n * 7 % 9) * 2_000_000L + 730_000) }, n * 400L) } }, setOf(0, 1, 2))
    }

    private companion object {
        const val TAG = "PreviewShape"
        const val PHOTO = 3
        const val WIDTH = 540
        const val HEIGHT = 960
    }
}
