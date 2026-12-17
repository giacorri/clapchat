package app.clapchat.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.HardwareRenderer
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.hardware.HardwareBuffer
import android.media.ImageReader
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.app.ui.FxFrame
import app.clapchat.app.ui.VideoFxShaders
import app.clapchat.shared.model.VideoFx
import app.clapchat.shared.model.VideoFxLook
import app.clapchat.shared.model.VideoFxLook.Pass
import app.clapchat.shared.model.VideoFxLook.Shader
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The preview's effect shaders on the phone's GPU: each compiles and changes the picture, the shake moves it by the
 * export renderer's own noise at any preview scale, and frames of the export's test project are written to the app's
 * external files (`fx-preview/`) to compare with the export's own frames.
 */
@RunWith(AndroidJUnit4::class)
class VideoFxPreviewTest {
    private val canvasW = 1080
    private val canvasH = 1920

    @Before fun runtimeShaders() = assumeTrue("runtime shaders need Android 13", Build.VERSION.SDK_INT >= 33)

    @Test fun CC_OVER_06_everyShaderCompilesAndChangesThePicture() {
        val samples = mapOf(
            Shader.Shake to mapOf("strength" to 3.0, "zoom" to 1.2),
            Shader.Glitch to mapOf("intensity" to 1.5),
            Shader.RgbSplit to mapOf("amount" to 0.02),
            Shader.SoftBlur to mapOf("amount" to 6.0),
            Shader.Crt to mapOf("noiseAmount" to 0.3),
            Shader.LightLeak to mapOf("intensity" to 1.0),
        )
        val input = barPicture(540, 960)
        samples.forEach { (shader, params) ->
            val out = render(input, listOf(Pass(shader, params)), 0.4f)
            val px = pixels(out)
            val before = pixels(input)
            val opaque = px.count { Color.alpha(it) > 0 }
            val changed = px.indices.count { colourDistance(px[it], before[it]) > 6 }
            Log.i(TAG, "$shader: ${opaque * 100 / px.size}% opaque, ${changed * 100 / px.size}% changed")
            assertTrue(opaque > px.size / 2, "$shader left the picture transparent")
            assertTrue(changed > 200, "$shader did not change the picture")
        }
    }

    @Test fun CC_OVER_06_shakeMovesThePictureByTheExportNoiseAtAnyScale() {
        val pass = VideoFxLook.passes(VideoFx.Shake, 0.6).single()
        listOf(1f, 0.5f).forEach { scale ->
            val w = (canvasW * scale).toInt(); val h = (canvasH * scale).toInt()
            val input = barPicture(w, h)
            listOf(6, 15, 24).forEach { f ->
                val time = f / 30f
                val out = render(input, listOf(pass), time)
                val bar = whiteRun(out, (h * 0.75f).toInt()) ?: error("no bar at frame $f")
                val expected = expectedBar(pass.params, time) * scale
                Log.i(TAG, "shake x$scale at $time s: bar at $bar, expected $expected")
                assertEquals(expected, bar, 2.0 * scale + 1.0, "bar at $time s, scale $scale")
            }
        }
    }

    /** The export test project's effects at the times of its saved frames (see EndToEndTest), at full size. */
    @Test fun CC_OVER_06_exportFramesForComparison() {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "fx-preview").apply { mkdirs() }
        val input = barPicture(canvasW, canvasH)
        val frames = listOf("1.2" to (VideoFx.Shake to 6), "1.5" to (VideoFx.Shake to 15), "3.2" to (VideoFx.Glitch to 6),
            "3.7" to (VideoFx.Vhs to 6), "4.2" to (VideoFx.LightLeak to 6), "4.7" to (VideoFx.Blur to 6))
        frames.forEach { (name, fx) ->
            val out = render(input, VideoFxLook.passes(fx.first, 0.6), fx.second / 30f)
            File(dir, "fx-$name.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        // The same at preview scale, to check the mapping does not depend on the layer's size.
        val half = barPicture(canvasW / 2, canvasH / 2)
        frames.forEach { (name, fx) ->
            val out = render(half, VideoFxLook.passes(fx.first, 0.6), fx.second / 30f)
            File(dir, "fx-$name-half.png").outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** Draw time of each effect on a preview-sized layer, against the same layer without one. */
    @Test fun CC_OVER_06_frameTime() {
        listOf(1000 to 1778, 700 to 1244).forEach { (w, h) ->
        val input = barPicture(w, h)
        val kinds = listOf<VideoFx?>(null, VideoFx.Shake, VideoFx.Glitch, VideoFx.RgbSplit, VideoFx.Vhs, VideoFx.LightLeak, VideoFx.Blur)
        kinds.forEach { kind ->
            val passes = kind?.let { VideoFxLook.passes(it, 0.6) }.orEmpty()
            val shaders = VideoFxShaders.compile(passes.map { it.shader })
            Offscreen(w, h).use { screen ->
                repeat(5) { screen.time(input, effect(shaders, passes, 0.1f * it, w, h)) }
                val n = 60
                val start = SystemClock.elapsedRealtimeNanos()
                repeat(n) { screen.time(input, effect(shaders, passes, it / 30f, w, h)) }
                val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1e6 / n
                Log.i(TAG, "frame time ${w}x$h ${kind ?: "none"}: ${"%.2f".format(ms)} ms")
            }
        }
        }
    }

    private fun effect(shaders: List<android.graphics.RuntimeShader>, passes: List<Pass>, time: Float, w: Int, h: Int): RenderEffect? =
        if (passes.isEmpty()) null
        else VideoFxShaders.effect(shaders, FxFrame(passes, time, canvasW.toFloat(), canvasH.toFloat(), 0f, 0f, canvasW.toFloat(), canvasH.toFloat()), w.toFloat(), h.toFloat())

    /** [input] filling the canvas, drawn through [passes] at its own size. */
    private fun render(input: Bitmap, passes: List<Pass>, time: Float): Bitmap {
        val shaders = VideoFxShaders.compile(passes.map { it.shader })
        return Offscreen(input.width, input.height).use { it.draw(input, effect(shaders, passes, time, input.width, input.height)) }
    }

    /** The export test clip: grey with a 20 px white bar at x = 530..549 of 1080, scaled to [w] x [h]. */
    private fun barPicture(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(0xFF808080.toInt())
        val s = w / canvasW.toFloat()
        c.drawRect(530 * s, 0f, 550 * s, h.toFloat(), Paint().apply { color = Color.WHITE })
        return b
    }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun colourDistance(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)),
        abs(Color.blue(a) - Color.blue(b)), abs(Color.alpha(a) - Color.alpha(b)))

    /** Centre of the white run on row [y], weighting partly white pixels at its edges. */
    private fun whiteRun(b: Bitmap, y: Int): Double? {
        var sum = 0.0; var weight = 0.0
        for (x in 0 until b.width) {
            val g = Color.green(b.getPixel(x, y))
            val wgt = ((g - 128) / 127.0).coerceIn(0.0, 1.0)
            sum += wgt * (x + 0.5); weight += wgt
        }
        return if (weight < 1.0) null else sum / weight
    }

    /** Where the export puts the bar's centre (x = 540 of 1080) at [time]: the shader's inverse at the middle row. */
    private fun expectedBar(params: Map<String, Double>, time: Float): Double {
        val t = time * params.getValue("speed").toFloat()
        val shakeX = (fbm(t, 0f) - 0.5f) * params.getValue("strength").toFloat() * 0.05f
        val angle = (fbm(t * 0.5f, t * 0.5f) - 0.5f) * params.getValue("rotation").toFloat() * 0.1f
        val zoom = params.getValue("zoom").toFloat() * (1f + sin(t * 0.5f) * 0.02f * params.getValue("breathe").toFloat())
        // Output row at 3/4 down is v = 0.25 in GL; the bar is where the sampled x is the source's middle:
        // (cos a * dx + sin a * dy) / zoom + shakeX = 0, with dy = 0.25 - 0.5.
        val dy = 0.25f - 0.5f
        val dx = (-shakeX * zoom - sin(angle) * dy) / cos(angle)
        return ((dx + 0.5f) * canvasW).toDouble()
    }

    /** The export renderer's camera-shake noise, in 32-bit floats as a GPU runs it. */
    private fun fbm(x: Float, y: Float): Float {
        fun fract(v: Float) = v - floor(v)
        fun hash(px: Float, py: Float): Float {
            var ax = fract(px * 123.34f); var ay = fract(py * 456.21f)
            val d = ax * (ax + 45.32f) + ay * (ay + 45.32f)
            ax += d; ay += d
            return fract(ax * ay)
        }
        fun noise(px: Float, py: Float): Float {
            val ix = floor(px); val iy = floor(py)
            var fx = px - ix; var fy = py - iy
            fx = fx * fx * (3f - 2f * fx); fy = fy * fy * (3f - 2f * fy)
            val a = hash(ix, iy); val b = hash(ix + 1, iy); val c = hash(ix, iy + 1); val d = hash(ix + 1, iy + 1)
            return (a + (b - a) * fx) + ((c + (d - c) * fx) - (a + (b - a) * fx)) * fy
        }
        var v = 0f; var amp = 0.5f; var px = x; var py = y
        repeat(4) { v += amp * noise(px, py); px *= 2f; py *= 2f; amp *= 0.5f }
        return v
    }

    /** A GPU surface off screen, drawing one bitmap through a render effect as a Compose layer does. */
    private class Offscreen(val w: Int, val h: Int) : AutoCloseable {
        private val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT)
        private val node = RenderNode("fx").apply { setPosition(0, 0, w, h) }
        private val renderer = HardwareRenderer().apply { setSurface(reader.surface); setContentRoot(node); isOpaque = false }

        fun draw(input: Bitmap, effect: RenderEffect?): Bitmap = present(input, effect) { image ->
            val buffer = image.hardwareBuffer!!
            Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB))!!.copy(Bitmap.Config.ARGB_8888, false).also { buffer.close() }
        }

        /** Draws a frame and waits for it on screen, without reading it back. */
        fun time(input: Bitmap, effect: RenderEffect?) = present(input, effect) { }

        private fun <T> present(input: Bitmap, effect: RenderEffect?, read: (android.media.Image) -> T): T {
            node.setRenderEffect(effect)
            val c = node.beginRecording(w, h)
            c.drawBitmap(input, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            node.endRecording()
            renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
            // The frame reaches the reader a moment after it is presented.
            var image = reader.acquireNextImage()
            while (image == null) { Thread.sleep(0, 200_000); image = reader.acquireNextImage() }
            return try { read(image) } finally { image.close() }
        }

        override fun close() { renderer.destroy(); reader.close() }
    }

    private companion object { const val TAG = "VideoFxPreviewTest" }
}
