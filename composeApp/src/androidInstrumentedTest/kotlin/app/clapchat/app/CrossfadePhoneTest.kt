package app.clapchat.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.PixelCopy
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.app.ui.ClipImages
import app.clapchat.app.ui.CutStills
import app.clapchat.app.ui.Fx
import app.clapchat.app.ui.PreviewStage
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crossfades
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Crossfades on the phone's screen, with the real player and the real stills: clips of one colour each, mixed. */
@RunWith(AndroidJUnit4::class)
class CrossfadePhoneTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val copies = HandlerThread("copies").apply { start() }
    private val sizes = listOf(304 to 540, 540 to 720, 720 to 540)
    private lateinit var scenario: ActivityScenario<ComponentActivity>
    private lateinit var player: ExoPreviewPlayer
    private lateinit var project: Project
    @Volatile private var stillsRead = 0

    @After fun release() {
        instrumentation.runOnMainSync { player.release() }
        scenario.close()
        copies.quitSafely()
        sizes.indices.forEach { file(it).delete() }
    }

    private fun file(i: Int) = File(context.cacheDir, "crossfade-$i.mp4")

    private fun show(count: Int, clipUs: Long, fadeUs: Long) {
        sizes.indices.forEach { i -> instrumentation.context.assets.open("shape-$i.mp4").use { input -> file(i).outputStream().use { input.copyTo(it) } } }
        val sources = sizes.indices.associate { "a$it" to MediaSource(file(it).toURI().toString(), keyframeEveryUs = Limits.PROXY_KEYFRAME_US) }
        project = Project(
            id = "fades", name = "Fades", createdAt = 0, updatedAt = 0,
            assets = sizes.mapIndexed { i, (w, h) -> AssetRef("a$i", "a$i", MediaKind.Video, 2_200_000, w, h) },
            tracks = listOf(Track("main", TrackKind.Video, List(count) {
                Clip("c$it", "a${it % 3}", 500_000, 500_000 + clipUs, transitionOut = if (fadeUs > 0) Transition(TransitionKind.Crossfade, fadeUs) else null)
            })),
        )
        scenario = ActivityScenario.launch(ComponentActivity::class.java)
        scenario.onActivity { activity ->
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            player = ExoPreviewPlayer(context)
            player.setTimeline(project, sources::get)
            val stills = CutStills()
            activity.setContent {
                val at by player.positionUs.collectAsState()
                LaunchedEffect(Unit) {
                    stills.keepAround(project, { player.positionUs.value }) { id, us -> readFrame(context, sources.getValue(id), us).also { if (it != null) stillsRead++ } }
                }
                Box(Modifier.requiredSize(with(LocalDensity.current) { WIDTH.toDp() }, with(LocalDensity.current) { HEIGHT.toDp() })) {
                    PreviewStage(project, at, null, player, ClipImages(), Fx(), { _, _, _ -> }, {}, { _, _, _ -> }, stills = stills)
                }
            }
        }
        Thread.sleep(2_500)
    }

    /** The colour near the top of the stage, away from the white square in the middle of the clips. */
    private fun colour(bitmap: Bitmap): IntArray? {
        lateinit var activity: ComponentActivity
        scenario.onActivity { activity = it }
        val top = IntArray(2).also { activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }[1]
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(activity.window, Rect(0, top, WIDTH, top + HEIGHT), bitmap, { result = it; done.countDown() }, Handler(copies.looper))
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return bitmap.getPixel(bitmap.width / 2, bitmap.height / 8).takeIf { result == PixelCopy.SUCCESS }?.let { intArrayOf(Color.red(it), Color.green(it), Color.blue(it)) }
    }

    private fun seek(us: Long, bitmap: Bitmap): IntArray {
        instrumentation.runOnMainSync { player.seekTo(us) }
        Thread.sleep(700)
        return checkNotNull(colour(bitmap))
    }

    @Test fun CC_OVER_10_theMixIsRightOnBothSidesOfTheCut() {
        show(3, SECOND, 400_000)
        assertEquals(4, stillsRead, "both pictures of both crossfades were read")
        val b = Bitmap.createBitmap(WIDTH / 2, HEIGHT / 2, Bitmap.Config.ARGB_8888)
        val from = seek(500_000, b); val to = seek(1_500_000, b)
        for (at in listOf(850_000L, 950_000L, 1_010_000L, 1_050_000L, 1_150_000L)) {
            val mix = Crossfades.at(project, at)!!.mix(at)
            val got = seek(at, b)
            val want = IntArray(3) { (from[it] + (to[it] - from[it]) * mix).toInt() }
            Log.i(TAG, "at $at: ${got.toList()} expected ${want.toList()}")
            assertTrue((0..2).all { abs(got[it] - want[it]) <= 10 }, "at $at: ${got.toList()}, expected ${want.toList()}")
        }
    }

    /** The way stills usually come: from the server's proxy, over HTTP, with the token. */
    @Test fun CC_OVER_10_aStillReadFromTheServerIsTheFilesOwnPicture() {
        show(2, SECOND, 400_000)
        val bytes = file(1).readBytes()
        val refused = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) { while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { thread(isDaemon = true) { runCatching { answer(it, bytes, refused) } } } }
            val url = "http://127.0.0.1:${server.localPort}/proxy"
            val at = 1_016_666L
            val started = SystemClock.elapsedRealtime()
            val remote = runBlocking { readFrame(context, MediaSource(url, mapOf("Authorization" to "Bearer t")), at) }
            assertEquals(0, refused.get(), "the token went with every request")
            Log.i(TAG, "still over HTTP: ${SystemClock.elapsedRealtime() - started} ms, ${remote?.width}x${remote?.height}")
            val local = runBlocking { readFrame(context, MediaSource(file(1).toURI().toString()), at) }
            assertTrue(checkNotNull(remote).asAndroidBitmap().sameAs(checkNotNull(local).asAndroidBitmap()))
            assertNull(runBlocking { readFrame(context, MediaSource(url), at) }, "without the token there is no picture, and no crash")
        }
    }

    /** One HTTP answer with byte ranges, as the server gives them; 401 without the token. */
    private fun answer(socket: Socket, bytes: ByteArray, refused: AtomicInteger) = socket.use {
        val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
        val out = it.getOutputStream()
        if (lines.none { l -> l.equals("Authorization: Bearer t", ignoreCase = true) }) {
            refused.incrementAndGet()
            out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        } else {
            val range = lines.firstOrNull { l -> l.startsWith("Range:", ignoreCase = true) }?.substringAfter("bytes=")?.split("-")
            val from = range?.get(0)?.toIntOrNull() ?: 0
            val to = range?.getOrNull(1)?.toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
            out.write(("HTTP/1.1 " + (if (range != null) "206 Partial Content\r\nContent-Range: bytes $from-$to/${bytes.size}" else "200 OK") +
                "\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(bytes, from, to - from + 1)
        }
        out.flush()
    }

    /** Longest wait between two frames of the interface, how many waits passed two frames, and the colours seen on the way. */
    private data class Run(val longestMs: Long, val late: Int, val frames: Int, val steps: List<Int>)

    private fun play(): Run {
        val gaps = ArrayList<Long>()
        var last = 0L
        var on = true
        val b = Bitmap.createBitmap(WIDTH / 2, HEIGHT / 2, Bitmap.Config.ARGB_8888)
        val seen = ArrayList<IntArray>()
        instrumentation.runOnMainSync {
            player.play()
            Choreographer.getInstance().postFrameCallback(object : Choreographer.FrameCallback {
                override fun doFrame(t: Long) {
                    if (!on) return
                    if (last != 0L) gaps += (t - last) / 1_000_000
                    last = t
                    Choreographer.getInstance().postFrameCallback(this)
                }
            })
        }
        val end = SystemClock.elapsedRealtime() + project.tracks[0].items.filterIsInstance<Clip>().sumOf { it.durationUs } / 1000 + 300
        while (SystemClock.elapsedRealtime() < end) { colour(b)?.let { seen += it }; Thread.sleep(5) }
        instrumentation.runOnMainSync { on = false }
        return Run(gaps.max(), gaps.count { it > 34 }, gaps.size, seen.zipWithNext { x, y -> (0..2).maxOf { abs(x[it] - y[it]) } })
    }

    @Test fun CC_OVER_10_playingThroughShortClipsHasNoJumpInColour() {
        show(12, 640_000, 400_000)
        val run = play()
        Log.i(TAG, "with crossfades: longest wait ${run.longestMs} ms, ${run.late} late of ${run.frames}; biggest colour steps ${run.steps.sortedDescending().take(12)}, looks ${run.steps.size}")
        assertTrue(run.steps.count { it > 90 } <= 1, "jumps in colour: ${run.steps.filter { it > 90 }}")
    }

    @Test fun plainCutsForComparison() {
        show(12, 640_000, 0)
        val run = play()
        Log.i(TAG, "plain cuts: longest wait ${run.longestMs} ms, ${run.late} late of ${run.frames}; biggest colour steps ${run.steps.sortedDescending().take(12)}, looks ${run.steps.size}")
        assertTrue(run.steps.count { it > 90 } >= 8, "the test sees a cut as a jump in colour")
    }

    private companion object {
        const val TAG = "CrossfadePhone"
        const val SECOND = 1_000_000L
        const val WIDTH = 540
        const val HEIGHT = 960
    }
}
