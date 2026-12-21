package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The preview places the picture the player really shows, which around a cut is not the clip under the playhead. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class PreviewPictureTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var picture by mutableStateOf<PreviewPicture?>(null)
    private var playhead by mutableLongStateOf(0L)
    private var project by mutableStateOf(project(Clip("tall", "phone", 0, SECOND), Clip("wide", "camera", 0, SECOND)))
    private var surface = IntSize.Zero

    private fun project(vararg clips: Clip) = Project(
        id = "p", name = "P", createdAt = 0, updatedAt = 0,
        assets = listOf(
            AssetRef("phone", "phone.mp4", MediaKind.Video, SECOND, 1080, 1920),
            AssetRef("camera", "camera.mp4", MediaKind.Video, SECOND, 1920, 1080),
        ),
        tracks = listOf(Track("main", TrackKind.Video, clips.toList())),
    )

    private val player = object : PreviewPlayer by FakePlayer() {
        override val picture get() = this@PreviewPictureTest.picture

        @Composable
        override fun Surface(modifier: Modifier, colorMatrix: FloatArray?) = Box(modifier.fillMaxSize().onSizeChanged { surface = it })
    }

    private fun show() = rule.setContent {
        Box(Modifier.size(180.dp, 320.dp)) {
            PreviewStage(project, playhead, null, player, ClipImages(), Fx(), { _, _, _ -> }, {}, { _, _, _ -> })
        }
    }

    private fun assertSurface(size: IntSize) { rule.waitForIdle(); assertEquals(size, surface) }

    @Test fun CC_CANVAS_06_theSurfaceKeepsTheShapeOfThePictureItShowsAcrossACut() {
        show()
        // Nothing shown yet: the clip under the playhead.
        assertSurface(TALL)
        picture = PreviewPicture("tall", "phone")
        // The playhead stops on the cut, or jumps past it, and the first clip's picture is still there.
        playhead = SECOND
        assertSurface(TALL)
        picture = PreviewPicture("wide", "camera")
        assertSurface(WIDE)
        // And the other way round: the next clip's picture comes a little before the playhead.
        playhead = SECOND - 30_000
        assertSurface(WIDE)
    }

    @Test fun CC_CANVAS_06_aReplacedOrDeletedClipKeepsItsShapeUntilTheNewPictureArrives() {
        show()
        picture = PreviewPicture("tall", "phone")
        assertSurface(TALL)
        // A tool swaps the clip's file for one of another shape.
        project = project(Clip("tall", "camera", 0, SECOND), Clip("wide", "camera", 0, SECOND))
        assertSurface(TALL)
        project = project(Clip("wide", "camera", 0, SECOND))
        assertSurface(TALL)
        picture = PreviewPicture("wide", "camera")
        assertSurface(WIDE)
    }

    private companion object {
        const val SECOND = 1_000_000L
        val TALL = IntSize(180, 320)
        val WIDE = IntSize(569, 320)
    }
}
