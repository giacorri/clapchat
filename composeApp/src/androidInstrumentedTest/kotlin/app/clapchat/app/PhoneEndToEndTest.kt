package app.clapchat.app

import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ServerVideo
import app.clapchat.shared.api.ToolRequest
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.clapchat.shared.model.AudioRole
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.StickerMotion
import app.clapchat.shared.model.VideoFx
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

    /** Reframe asked from the phone comes back as one undoable edit, and a 3:4 project exports at 3:4. */
    @Test fun CC_AI_05_CC_CANVAS_01_reframeAndThreeFourFromThePhone() {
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
        val project = app.newProject("Reframe ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(listOf(media), null)
            val assetId = editor.project.assets.single().id
            waitFor(120_000, "upload") { platform.uploads.value[assetId]?.done == true }
            val clipId = TimelineOps.clips(editor.project).single().id
            fun reframe(): String {
                editor.clearNotice()
                editor.runTool(ToolRequest(ToolKind.Reframe, clipId = clipId))
                waitFor(120_000, "reframe") { editor.state.value.let { it.tool == null && it.notice != null } }
                return editor.state.value.notice!!
            }
            // The clip is 9:16: in a 9:16 project there is nothing to do, in a 3:4 one it can move up and down.
            assertEquals("Nothing to reframe: this clip already fits the 9:16 frame", reframe())
            editor.edit { TimelineOps.setFormat(it, AspectFormat.ThreeFour) }
            reframe()
            assertEquals(listOf(AnimatedProperty.Y), TimelineOps.clips(editor.project).single().keyframes.map { it.property })
            editor.undo()
            assertTrue(TimelineOps.clips(editor.project).single().keyframes.isEmpty(), "undo takes the framing away")
            editor.redo()

            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val r = android.media.MediaMetadataRetriever()
            r.setDataSource(target, Uri.parse(saved.uri))
            val size = listOf(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).map { r.extractMetadata(it) }
            r.release()
            assertEquals(listOf("1080", "1440"), size)
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            app.deleteProject(project.id)
            file.delete()
            scenario.close()
        }
    }

    /** A video already on the server's disks, found folder by folder and added from the phone: nothing is uploaded, and it exports. */
    @Test fun CC_EDIT_13_anOriginalOnTheServerIsAddedAndExportedFromThePhone() {
        assumeTrue("pass -e clapchatUrl and -e clapchatToken to run against a server", url != null && token != null)
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val scenario = ActivityScenario.launch(ComponentActivity::class.java).moveToState(Lifecycle.State.CREATED)
        lateinit var platform: Platform
        scenario.onActivity { platform = AndroidPlatform(it) }
        val app = AppModel(platform)
        runBlocking { app.testAndPair(listOf(url!!), token!!) }.getOrElse { fail("pairing failed: ${it.message}") }
        val client = app.client()!!
        assumeTrue("the server has no LINK_ROOTS", runBlocking { client.info() }.originals)
        val video = runBlocking {
            val folders = ArrayDeque(client.originals(null).folders.filter { !it.offline })
            var found: ServerVideo? = null
            while (found == null && folders.isNotEmpty()) {
                val list = client.originals(folders.removeFirst().path)
                found = list.videos.firstOrNull { it.readable && it.durationUs != null }
                folders.addAll(list.folders.filter { !it.offline })
            }
            found
        } ?: fail("no readable video in the server's folders")
        val project = app.newProject("Originals ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            var failure: String? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync { editor.addOriginal(video, null, onAdded = {}) { failure = it } }
            waitFor(60_000, "the original") { failure != null || TimelineOps.clips(editor.project).isNotEmpty() }
            assertEquals(null, failure)
            assertEquals(video.durationUs, editor.project.assets.single().durationUs)
            assertTrue(platform.uploads.value.isEmpty(), "nothing leaves the phone")
            editor.edit { p -> TimelineOps.split(p, 2_000_000) }
            editor.edit { p -> TimelineOps.delete(p, TimelineOps.clips(p).last().id) }
            waitFor(300_000, "the light copy") { runBlocking { client.asset(editor.project.assets.single().id) }.state == AssetState.Ready }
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
     * Stickers and effects made on the phone and exported through the server: a built-in sticker popping in over the
     * clip, a picture from the phone as a second one, a shake and a light leak over stretches and a flash at the start.
     * The video is copied to the app's external files (stickers-effects.mp4) so its frames can be checked on the
     * computer against what the preview showed.
     */
    @Test fun CC_OVER_02_CC_OVER_06_stickersAndEffectsExportFromThePhone() {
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
        val project = app.newProject("Stickers ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(listOf(media), null)
            val assetId = editor.project.assets.single().id
            waitFor(120_000, "upload") { platform.uploads.value[assetId]?.done == true }
            val catalog = runBlocking { app.client()!!.stickers() }
            assertTrue(catalog.size >= 40, "${catalog.size} stickers")
            editor.addSticker(catalog.first { it.id == "label-wow" }, 500_000)
            waitFor(30_000, "the sticker") { TimelineOps.stickers(editor.project).isNotEmpty() }
            val st = TimelineOps.stickers(editor.project).single()
            editor.edit { p -> TimelineOps.updateSticker(p, st.id) { it.copy(durationUs = 2_000_000, motionIn = StickerMotion.Pop, transform = it.transform.copy(x = 0.5, y = 0.3, rotation = -10.0)) } }
            editor.addFx(VideoFx.Flash, 0)
            editor.addFx(VideoFx.Shake, 1_000_000)
            editor.edit { p -> TimelineOps.updateFx(p, TimelineOps.fxItems(p).last().id) { it.copy(durationUs = 1_000_000) } }
            editor.addFx(VideoFx.LightLeak, 2_000_000)
            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val out = File(target.getExternalFilesDir(null), "stickers-effects.mp4")
            target.contentResolver.openInputStream(Uri.parse(saved.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
            assertTrue(out.length() > 10_000, "the saved video is ${out.length()} bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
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

    /**
     * A voice-over take recorded by the phone's own microphone and a clip's sound taken out, exported through the
     * server. The clip (a 440 Hz tone) plays twice: its first copy has its sound extracted, the second keeps it, so
     * the export can show the extracted sound is as loud as the kept one, never doubled. While the take records,
     * the phone plays a 1.5 kHz beep for the microphone to hear, so the voice is easy to find in the export.
     * Needs the microphone granted beforehand (`pm grant app.clapchat.app android.permission.RECORD_AUDIO`).
     * The video is copied to the app's external files (voice-over.mp4) to measure on the computer.
     */
    @Test fun CC_EDIT_09_CC_AUDIO_03_voiceAndExtractedSoundExportFromThePhone() {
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
        val project = app.newProject("Voice-over ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        var take: VoiceTake? = null
        try {
            editor.addMedia(listOf(media, media), null)
            editor.project.assets.forEach { a -> waitFor(120_000, "upload of ${a.name}") { platform.uploads.value[a.id]?.done == true } }
            editor.extractAudio(TimelineOps.clips(editor.project)[0].id)

            val voice = checkNotNull(platform.voice)
            var allowed: Boolean? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync { voice.allowMicrophone { allowed = it } }
            assertEquals(true, allowed, "grant RECORD_AUDIO to the app first")
            assertTrue(voice.startTake(), "the microphone did not start")
            Thread.sleep(300)
            beep(1500.0, 1_500)
            Thread.sleep(300)
            take = checkNotNull(voice.stopTake()) { "nothing was recorded" }
            assertTrue(take.durationUs in 1_800_000L..2_600_000L, "the take lasts ${take.durationUs} µs")
            val assetId = editor.addVoiceTake(take, 3_500_000)
            waitFor(120_000, "upload of the take") { platform.uploads.value[assetId]?.done == true }
            val sounds = TimelineOps.sounds(editor.project)
            assertEquals(2, sounds.size)

            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val out = File(target.getExternalFilesDir(null), "voice-over.mp4")
            target.contentResolver.openInputStream(Uri.parse(saved.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
            assertTrue(out.length() > 10_000, "the saved video is ${out.length()} bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            if (args.getString("keepProject") != "true") app.deleteProject(project.id)
            take?.let { Uri.parse(it.uri).path?.let { path -> File(path).delete() } }
            file.delete()
            scenario.close()
        }
    }

    /**
     * Library music and a sound effect added from the phone, with a voice (a 1.5 kHz tone written on the phone and
     * added as a take) over the music, exported through the server. The video is copied to the app's external files
     * (audio-library.mp4) to measure on the computer: the music must step down by [app.clapchat.shared.model.Limits.DUCK_LEVEL]
     * under the voice and come back after it, the effect must sound at its place.
     */
    @Test fun CC_AUDIO_01_CC_AUDIO_02_CC_AUDIO_10_libraryMusicAndEffectExportAndStepDownUnderAVoice() {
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
        val tone = File(target.cacheDir, "e2e-voice.wav").also { writeTone(it, 1500.0, 1_500) }
        val project = app.newProject("Audio library ${System.currentTimeMillis()}")
        val editor = EditorModel(app, project)
        var galleryUri: String? = null
        try {
            editor.addMedia(listOf(media, media), null)
            editor.project.assets.forEach { a -> waitFor(120_000, "upload of ${a.name}") { platform.uploads.value[a.id]?.done == true } }
            // The clips' own tone off, so only the library and the voice are heard.
            TimelineOps.clips(editor.project).forEach { c -> editor.edit { TimelineOps.setMuted(it, c.id, true) } }

            val library = runBlocking { app.client()!!.library() }
            val music = library.first { it.id == "music-chill-lofi" }
            val whoosh = library.first { it.id == "sfx-whoosh" }
            var failed: String? = null
            editor.addLibrary(music, 0) { failed = it }
            waitFor(60_000, "library music") { failed != null || TimelineOps.sounds(editor.project).size == 1 }
            editor.addLibrary(whoosh, 1_000_000) { failed = it }
            waitFor(60_000, "library effect") { failed != null || TimelineOps.sounds(editor.project).size == 2 }
            assertEquals(null, failed)
            val voiceId = editor.addVoiceTake(VoiceTake(Uri.fromFile(tone).toString(), tone.length(), 1_500_000, "audio/wav"), 3_000_000)
            waitFor(120_000, "upload of the voice") { platform.uploads.value[voiceId]?.done == true }
            val sounds = TimelineOps.sounds(editor.project)
            assertEquals(listOf(AudioRole.Music, AudioRole.Effect, AudioRole.Voice).sorted(),
                sounds.map { it.role }.sorted())
            assertTrue(sounds.first { it.role == AudioRole.Music }.duckUnderVoice)

            editor.startExport()
            waitFor(300_000, "export") { editor.export.value.let { it is ExportUi.Saved || it is ExportUi.Failed } }
            val saved = editor.export.value as? ExportUi.Saved ?: fail("export failed: ${editor.export.value}")
            galleryUri = saved.uri
            val out = File(target.getExternalFilesDir(null), "audio-library.mp4")
            target.contentResolver.openInputStream(Uri.parse(saved.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
            assertTrue(out.length() > 10_000, "the saved video is ${out.length()} bytes")
        } finally {
            editor.close()
            galleryUri?.let { target.contentResolver.delete(Uri.parse(it), null, null) }
            if (args.getString("keepProject") != "true") app.deleteProject(project.id)
            file.delete()
            tone.delete()
            scenario.close()
        }
    }

    /** A mono 16-bit WAV of a sine at [hz], for [ms], at half scale. */
    private fun writeTone(f: File, hz: Double, ms: Int) {
        val rate = 48_000
        val n = rate * ms / 1000
        val data = java.nio.ByteBuffer.allocate(44 + n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(rate).putInt(rate * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(n * 2)
        repeat(n) { i -> data.putShort((kotlin.math.sin(2 * Math.PI * hz * i / rate) * 0.5 * Short.MAX_VALUE).toInt().toShort()) }
        f.writeBytes(data.array())
    }

    /** A sine at [hz] from the phone's speaker, for [ms], so the microphone has something unmistakable to hear. */
    private fun beep(hz: Double, ms: Int) {
        val rate = 48_000
        val samples = ShortArray(rate * ms / 1000) { i -> (kotlin.math.sin(2 * Math.PI * hz * i / rate) * 0.6 * Short.MAX_VALUE).toInt().toShort() }
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(android.media.AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build()
        // The test phone usually sits muted: turn the media sound up for the beep, then put it back.
        val audio = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(android.media.AudioManager::class.java)
        val stream = android.media.AudioManager.STREAM_MUSIC
        val volume = audio.getStreamVolume(stream)
        val muted = audio.isStreamMute(stream)
        try {
            audio.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_UNMUTE, 0)
            audio.setStreamVolume(stream, audio.getStreamMaxVolume(stream) / 2, 0)
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(ms.toLong() + 100)
        } finally {
            track.release()
            audio.setStreamVolume(stream, volume, 0)
            if (muted) audio.adjustStreamVolume(stream, android.media.AudioManager.ADJUST_MUTE, 0)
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
