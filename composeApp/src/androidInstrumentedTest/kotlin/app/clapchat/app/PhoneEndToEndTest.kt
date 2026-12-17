package app.clapchat.app

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.TimelineOps
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The app on a real phone against a real server: pair, import a clip, edit it, export it to the
 * gallery. Opt-in and never in CI: it runs only when the server is given as instrumentation arguments
 * (see docs/TESTING.md), so a plain connectedAndroidTest without them does nothing here.
 */
@RunWith(AndroidJUnit4::class)
class PhoneEndToEndTest {
    private val args = InstrumentationRegistry.getArguments()
    private val url: String? = args.getString("clapchatUrl")
    private val token: String? = args.getString("clapchatToken")

    @Test fun pairImportEditExportToGallery() {
        assumeTrue("pass -e clapchatUrl and -e clapchatToken to run against a server", url != null && token != null)
        val target = InstrumentationRegistry.getInstrumentation().targetContext

        // The platform registers its pickers, which Android allows only before the activity starts.
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).moveToState(Lifecycle.State.CREATED)
        lateinit var platform: Platform
        scenario.onActivity { platform = AndroidPlatform(it) }
        val app = AppModel(platform)

        // 1. Pair.
        runBlocking { app.testAndPair(listOf(url!!), token!!) }.getOrElse { fail("pairing failed: ${it.message}") }

        // 2. Import a 3 s clip shipped with the test, as the picker would hand it over.
        val file = File(target.cacheDir, "e2e-clip.mp4")
        InstrumentationRegistry.getInstrumentation().context.assets.open("e2e-clip.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
        val media = LocalMedia(Uri.fromFile(file).toString(), "e2e-clip.mp4", "video/mp4", file.length(), MediaKind.Video, 3_000_000, 320, 568, true)
        val project = app.newProject("End-to-end ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(listOf(media), null)
            val assetId = editor.project.assets.single().id
            waitFor(120_000, "upload") { platform.uploads.value[assetId]?.done == true }
            assertTrue(platform.uploads.value[assetId]?.failed != true, "upload failed: ${platform.uploads.value[assetId]?.error}")

            // 3. Edit: split at 1 s and drop the first part.
            editor.edit { TimelineOps.split(it, 1_000_000) }
            editor.edit { TimelineOps.delete(it, TimelineOps.clips(it).first().id) }
            assertEquals(2_000_000, TimelineOps.totalDurationUs(editor.project))

            // 4. Export to the gallery.
            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val size = target.contentResolver.openFileDescriptor(Uri.parse(saved.uri), "r")!!.use { it.statSize }
            assertTrue(size > 10_000, "the saved video is $size bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            app.deleteProject(project.id)
            file.delete()
            scenario.close()
        }
    }

    /**
     * Three texts in three fonts made on the phone and exported through the server: the video is copied
     * to the app's external files (text-fonts.mp4) so its frames can be checked on the computer.
     */
    @Test fun CC_OVER_03_textFontsExportFromThePhone() {
        assumeTrue("pass -e clapchatUrl and -e clapchatToken to run against a server", url != null && token != null)
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).moveToState(Lifecycle.State.CREATED)
        lateinit var platform: Platform
        scenario.onActivity { platform = AndroidPlatform(it) }
        val app = AppModel(platform)
        runBlocking { app.testAndPair(listOf(url!!), token!!) }.getOrElse { fail("pairing failed: ${it.message}") }

        val file = File(target.cacheDir, "e2e-clip.mp4")
        InstrumentationRegistry.getInstrumentation().context.assets.open("e2e-clip.mp4").use { input -> file.outputStream().use { input.copyTo(it) } }
        val media = LocalMedia(Uri.fromFile(file).toString(), "e2e-clip.mp4", "video/mp4", file.length(), MediaKind.Video, 3_000_000, 320, 568, true)
        val project = app.newProject("Fonts ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(listOf(media), null)
            val assetId = editor.project.assets.single().id
            waitFor(120_000, "upload") { platform.uploads.value[assetId]?.done == true }
            listOf("Anton", "Unbounded", "Pinyon Script").forEachIndexed { i, family ->
                editor.edit { TimelineOps.addText(it, "Città è", i * 1_000_000L) { "font$i" } }
                editor.edit { p -> TimelineOps.updateText(p, "font$i") { it.copy(durationUs = 1_000_000, style = it.style.copy(fontFamily = family, size = 0.07, bold = false)) } }
            }
            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val out = File(target.getExternalFilesDir(null), "text-fonts.mp4")
            target.contentResolver.openInputStream(Uri.parse(saved.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
            assertTrue(out.length() > 10_000, "the saved video is ${out.length()} bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            // -e keepProject true leaves the project to look at in the app; delete it there afterwards.
            if (args.getString("keepProject") != "true") app.deleteProject(project.id)
            file.delete()
            scenario.close()
        }
    }

    /**
     * Keyframes made on the phone and exported through the server: a slow zoom on a photo (a checkerboard, so the
     * zoom shows as squares growing) and the clip turning and sliding between two diamonds. The video is copied
     * to the app's external files (keyframes.mp4) so its frames can be checked on the computer.
     */
    @Test fun CC_AI_09_keyframesExportFromThePhone() {
        assumeTrue("pass -e clapchatUrl and -e clapchatToken to run against a server", url != null && token != null)
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).moveToState(Lifecycle.State.CREATED)
        lateinit var platform: Platform
        scenario.onActivity { platform = AndroidPlatform(it) }
        val app = AppModel(platform)
        runBlocking { app.testAndPair(listOf(url!!), token!!) }.getOrElse { fail("pairing failed: ${it.message}") }

        val clip = File(target.cacheDir, "e2e-clip.mp4")
        InstrumentationRegistry.getInstrumentation().context.assets.open("e2e-clip.mp4").use { input -> clip.outputStream().use { input.copyTo(it) } }
        // A 1080x1920 checkerboard of 120 px squares with a red centre square.
        val photo = File(target.cacheDir, "e2e-checker.png")
        val bmp = android.graphics.Bitmap.createBitmap(1080, 1920, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bmp)
        val paint = android.graphics.Paint()
        for (y in 0 until 16) for (x in 0 until 9) {
            paint.color = if ((x + y) % 2 == 0) android.graphics.Color.WHITE else android.graphics.Color.rgb(30, 40, 60)
            canvas.drawRect(x * 120f, y * 120f, x * 120f + 120f, y * 120f + 120f, paint)
        }
        paint.color = android.graphics.Color.RED
        canvas.drawRect(480f, 900f, 600f, 1020f, paint)
        photo.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        val media = listOf(
            LocalMedia(Uri.fromFile(clip).toString(), "e2e-clip.mp4", "video/mp4", clip.length(), MediaKind.Video, 3_000_000, 320, 568, true),
            LocalMedia(Uri.fromFile(photo).toString(), "e2e-checker.png", "image/png", photo.length(), MediaKind.Image, 0, 1080, 1920, false),
        )
        val project = app.newProject("Keyframes ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(media, null)
            editor.project.assets.forEach { a -> waitFor(120_000, "upload of ${a.name}") { platform.uploads.value[a.id]?.done == true } }
            val (video, still) = TimelineOps.clips(editor.project)
            // The clip: a diamond at its start, then at 2 s turned by 30 degrees, zoomed and moved right.
            editor.toggleKeyframe(video.id, 0)
            editor.editTransform(video.id, 2_000_000) { it.copy(x = 0.7, scale = 1.4, rotation = 30.0) }
            // The photo: the slow zoom, as the panel's one tap does.
            editor.slowZoom(still.id)
            assertEquals(2, TimelineOps.keyframeTimes(TimelineOps.clips(editor.project)[1].keyframes).size)
            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val out = File(target.getExternalFilesDir(null), "keyframes.mp4")
            target.contentResolver.openInputStream(Uri.parse(saved.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
            assertTrue(out.length() > 10_000, "the saved video is ${out.length()} bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            if (args.getString("keepProject") != "true") app.deleteProject(project.id)
            clip.delete(); photo.delete()
            scenario.close()
        }
    }

    private fun waitFor(timeoutMs: Long, what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!done()) {
            if (System.currentTimeMillis() > end) fail("$what did not finish in ${timeoutMs / 1000} s")
            Thread.sleep(500)
        }
    }
}
