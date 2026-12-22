package app.clapchat.app

import android.graphics.Bitmap
import android.graphics.Color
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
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
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.assertTrue

/**
 * A see-through video over crossfaded clips on the phone's screen. Both files get brighter by two levels with every
 * frame, so the difference between them tells how many frames the overlay is off. Across the overlay: nothing, the
 * ramp, half-clear red, nothing.
 */
@RunWith(AndroidJUnit4::class)
class LayerPhoneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val copies = HandlerThread("copies").apply { start() }
    private val files = listOf("ramp.mp4", "ramp-layer.mp4")
    private val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var player: ExoPreviewPlayer

    @After fun release() {
        instrumentation.runOnMainSync { player.release() }
        scenario.close()
        copies.quitSafely()
        files.forEach { File(context.cacheDir, it).delete() }
    }

    private fun show() {
        files.forEach { f -> instrumentation.context.assets.open(f).use { input -> File(context.cacheDir, f).outputStream().use { input.copyTo(it) } } }
        fun source(f: String, stacked: Boolean = false) = MediaSource(File(context.cacheDir, f).toURI().toString(), keyframeEveryUs = Limits.PROXY_KEYFRAME_US, stacked = stacked)
        val sources = mapOf("ramp" to source("ramp.mp4"), "cut" to source("ramp.mp4").copy(layer = source("ramp-layer.mp4", stacked = true)))
        val project = Project(
            id = "layer", name = "Layer", createdAt = 0, updatedAt = 0,
            assets = listOf(AssetRef("ramp", "ramp", MediaKind.Video, 3_500_000, 270, 480), AssetRef("cut", "cut", MediaKind.Video, 3_500_000, 270, 480)),
            tracks = listOf(
                Track("main", TrackKind.Video, listOf(
                    Clip("c0", "ramp", 0, 1_500_000, transitionOut = Transition(TransitionKind.Crossfade, 400_000)),
                    Clip("c1", "ramp", 1_500_000, 3_400_000),
                )),
                Track("over", TrackKind.Video, listOf(OverlayItem("o", "cut", 500_000, 500_000, 2_700_000, transform = Transform(scale = 1.0)))),
            ),
        )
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
        Thread.sleep(2_000)
    }

    /** The four columns of the picture on screen, left to right. */
    private fun columns(): List<IntArray>? {
        lateinit var activity: ComponentActivity
        scenario.onActivity { activity = it }
        val top = IntArray(2).also { activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }[1]
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(activity.window, Rect(0, top, WIDTH, top + HEIGHT), bitmap, { result = it; done.countDown() }, Handler(copies.looper))
        assertTrue(done.await(5, TimeUnit.SECONDS))
        if (result != PixelCopy.SUCCESS) return null
        return (0..3).map { i -> bitmap.getPixel(WIDTH * (2 * i + 1) / 8, HEIGHT / 3).let { intArrayOf(Color.red(it), Color.green(it), Color.blue(it)) } }
    }

    /** The picture once the clip below shows its frame of [us]: the decoder may take a moment after a jump. */
    private fun settled(us: Long): List<IntArray> {
        val want = us / 33_333 * LEVELS_A_FRAME
        val end = SystemClock.elapsedRealtime() + 4_000
        while (true) {
            Thread.sleep(300)
            val c = columns()
            if (c != null && abs(c[0][1] - want) <= 1.5 * LEVELS_A_FRAME) return c
            assertTrue(SystemClock.elapsedRealtime() < end, "the clip below never came to $us: ${c?.map { it.toList() }}, expected $want")
        }
    }

    private fun framesOff(c: List<IntArray>) = (c[1][1] - c[0][1]) / LEVELS_A_FRAME

    @Test fun CC_OVER_01_aSeeThroughVideoIsMixedAndOnTheSameFrame() {
        show()
        for (at in listOf(700_000L, 1_200_000L, 1_400_000L, 1_510_000L, 1_650_000L, 2_300_000L)) {
            instrumentation.runOnMainSync { player.seekTo(at) }
            val c = settled(at)
            Log.i(TAG, "at $at: ${c.map { it.toList() }}, ${framesOff(c)} frames off")
            assertTrue(abs(c[3][1] - c[0][1]) <= 3, "the clear sides show what is below, at $at: ${c.map { it.toList() }}")
            assertTrue(abs(framesOff(c)) < 1.0, "at $at the overlay is ${framesOff(c)} frames off")
            // Half of a full red over the grey below.
            val grey = c[0][1]
            assertTrue(abs(c[2][0] - (grey + 255) / 2) <= 12 && abs(c[2][1] - grey / 2) <= 12, "half-clear red at $at: ${c[2].toList()} over $grey")
        }
        instrumentation.runOnMainSync { player.seekTo(3_000_000) }
        val after = settled(3_000_000)
        assertTrue(after.all { abs(it[1] - after[0][1]) <= 3 }, "nothing is left once it ends: ${after.map { it.toList() }}")
    }

    @Test fun CC_OVER_01_itStaysInStepWhilePlaying() {
        show()
        instrumentation.runOnMainSync { player.seekTo(0) }
        Thread.sleep(700)
        instrumentation.runOnMainSync { player.play() }
        val seen = ArrayList<Triple<Long, Double, Boolean>>()
        val end = SystemClock.elapsedRealtime() + 2_600
        while (SystemClock.elapsedRealtime() < end) {
            val at = player.positionUs.value
            columns()?.takeIf { at in 600_000..2_600_000 }?.let { c -> seen += Triple(at, framesOff(c), abs(c[2][0] - c[2][1]) > 60) }
            Thread.sleep(5)
        }
        val off = seen.map { abs(it.second) }.sorted()
        Log.i(TAG, "playing: ${seen.size} looks, off by ${off[off.size / 2]} (half), ${off[off.size * 9 / 10]} (nine in ten), ${off.last()} (most) frames; ${seen.map { "%.1f".format(it.second) }}")
        assertTrue(seen.size >= 20 && seen.all { it.third }, "the overlay was there in every look")
        assertTrue(off[off.size / 2] <= 1.0 && off[off.size * 9 / 10] <= 2.5, "off by ${off[off.size / 2]} frames half of the time, ${off[off.size * 9 / 10]} at worst in nine looks of ten")
    }

    private companion object {
        const val TAG = "LayerPhone"
        const val WIDTH = 540
        const val HEIGHT = 960
        /** Two levels of studio range on a screen's full range. */
        const val LEVELS_A_FRAME = 2 * 255.0 / 219
    }
}
