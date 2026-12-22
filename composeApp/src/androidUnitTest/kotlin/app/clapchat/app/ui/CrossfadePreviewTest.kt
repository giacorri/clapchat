package app.clapchat.app.ui

import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.PreviewPicture
import app.clapchat.app.PreviewPlayer
import app.clapchat.app.testing.FakePlayer
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.Track
import app.clapchat.shared.model.TrackKind
import app.clapchat.shared.model.Transform
import app.clapchat.shared.model.Transition
import app.clapchat.shared.model.TransitionKind
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A crossfade in the preview is a mix of the two clips, each in its own place, with no step where the player changes clip. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class CrossfadePreviewTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var picture by mutableStateOf<PreviewPicture?>(PreviewPicture("a", "red"))
    private var playhead by mutableLongStateOf(0L)
    private val shot = File.createTempFile("crossfade", ".png").apply { deleteOnExit() }
    private val reads = mutableListOf<Pair<String, Long>>()

    private fun project(incoming: Transform = Transform()) = Project(
        id = "p", name = "P", createdAt = 0, updatedAt = 0,
        assets = listOf("red", "blue").map { AssetRef(it, "$it.mp4", MediaKind.Video, 3 * SECOND, 1080, 1440) },
        tracks = listOf(Track("main", TrackKind.Video, listOf(
            Clip("a", "red", SECOND, 2 * SECOND, transform = Transform(scale = 1.3), transitionOut = Transition(TransitionKind.Crossfade, 400_000)),
            Clip("b", "blue", SECOND, 2 * SECOND, transform = incoming),
        ))),
    )

    private val player = object : PreviewPlayer by FakePlayer() {
        override val picture get() = this@CrossfadePreviewTest.picture

        @Composable
        override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) =
            Box(modifier.background(if (this@CrossfadePreviewTest.picture?.assetId == "red") Color.Red else Color.Blue))
    }

    private fun show(p: Project) {
        val stills = CutStills()
        rule.setContent {
            LaunchedEffect(Unit) { stills.keepAround(p, { playhead }) { id, at -> reads += id to at; still(if (id == "red") Color.Red else Color.Blue) } }
            Box(Modifier.size(180.dp, 320.dp).testTag("stage")) {
                PreviewStage(p, playhead, null, player, ClipImages(), Fx(), { _, _, _ -> }, {}, { _, _, _ -> }, stills = stills)
            }
        }
        rule.waitUntil(5_000) { reads.size == 2 }
        rule.waitForIdle()
    }

    private fun still(c: Color): ImageBitmap = android.graphics.Bitmap.createBitmap(9, 12, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(c.toArgb()) }.asImageBitmap()

    /** Red and blue at a point, 0..255, with [clip]'s picture on the player. */
    private fun colour(atUs: Long, clip: String, x: Int = 90, y: Int = 160): Pair<Int, Int> {
        playhead = atUs
        picture = if (clip == "a") PreviewPicture("a", "red") else PreviewPicture("b", "blue")
        rule.waitForIdle()
        // Record always writes the file: the plain test task would skip a capture.
        rule.onNodeWithTag("stage").captureRoboImage(shot, RoborazziOptions(taskType = RoborazziTaskType.Record))
        val px = BitmapFactory.decodeFile(shot.path).getPixel(x, y)
        return android.graphics.Color.red(px) to android.graphics.Color.blue(px)
    }

    private fun assertMix(share: Double, got: Pair<Int, Int>) =
        assertTrue(abs(got.first - 255 * (1 - share)) <= 3 && abs(got.second - 255 * share) <= 3, "$got for $share of the second clip")

    @Test fun CC_OVER_10_thePreviewMixesBothClipsEvenlyAcrossTheCut() {
        show(project())
        // The incoming clip's first picture and the outgoing one's last, half a frame inside their windows.
        assertEquals(listOf("blue" to 1_016_666L, "red" to 1_983_334L), reads)
        assertMix(0.0, colour(700_000, "a"))
        assertMix(0.25, colour(900_000, "a"))
        // At the cut the player may still show the first clip or already the second: the picture is the same.
        assertMix(0.5, colour(SECOND, "a")); assertMix(0.5, colour(SECOND, "b"))
        assertMix(0.5, colour(SECOND, "b", 2, 2))
        assertMix(0.75, colour(1_100_000, "b"))
        assertMix(1.0, colour(1_250_000, "b"))
    }

    @Test fun CC_OVER_10_eachClipOfTheMixKeepsItsOwnPlace() {
        show(project(incoming = Transform(scale = 0.5)))
        // The second clip leaves black around it, which fades in with it.
        assertMix(0.25, colour(900_000, "a"))
        val (red, blue) = colour(900_000, "a", 5, 5)
        assertTrue(abs(red - 191) <= 3 && blue <= 3, "outside the second clip: $red, $blue")
    }

    private companion object { const val SECOND = 1_000_000L }
}
