package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.Fixtures.SECOND
import app.clapchat.shared.model.ToolKind
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Visual regression on the key screens. Goldens live in src/androidUnitTest/screenshots (mdpi, so
 * they stay small); `./gradlew :composeApp:recordRoborazziDebug` rewrites them after a wanted change,
 * `verifyRoborazziDebug` fails on any other.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class EditorScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val allTools = listOf(ToolKind.Reverse, ToolKind.Freeze, ToolKind.SlowMotion, ToolKind.Denoise, ToolKind.Reframe,
        ToolKind.Captions, ToolKind.CutSilences, ToolKind.FlipH, ToolKind.FlipV)

    private fun editor(paired: Boolean = false): EditorRobot {
        val project = Fixtures.threeClips()
        val server = if (paired) FakeServer(allTools).also { it.projects[project.id] = project } else null
        val robot = EditorRobot(rule, FakePlatform(server), project.id)
        if (paired) robot.connect()
        robot.open(project)
        return robot
    }

    private fun shot(name: String) = rule.onRoot().captureRoboImage("src/androidUnitTest/screenshots/$name.png")

    @Test fun editorIdle() { editor(); shot("editor") }

    @Test fun editorClipSelected() { editor(paired = true).tapClipAt(1 * SECOND); shot("editor_clip_selected") }

    @Test @Config(qualifiers = "w760dp-h360dp-mdpi") fun editorLandscape() { editor(); shot("editor_landscape") }

    private fun clipPanel(tool: String, name: String, paired: Boolean = false) {
        val robot = editor(paired)
        robot.tapClipAt(1 * SECOND)
        robot.tool(tool)
        shot(name)
    }

    @Test fun panelSpeed() = clipPanel("Speed", "panel_speed")
    @Test fun panelVolume() = clipPanel("Volume", "panel_volume")
    @Test fun panelAdjust() = clipPanel("Adjust", "panel_adjust")
    @Test fun panelCrop() = clipPanel("Crop", "panel_crop", paired = true)
    @Test fun panelTransition() = clipPanel("Transition", "panel_transition")
    @Test fun panelSlowMotion() = clipPanel("Slow-mo", "panel_slowmo", paired = true)

    @Test fun panelText() { editor().tool("Text"); shot("panel_text") }
    @Test fun panelFormat() { editor().tool("Format"); shot("panel_format") }
    @Test fun panelCaptions() { editor(paired = true).tool("Captions"); shot("panel_captions") }
    @Test fun panelSilences() { editor(paired = true).tool("Silences"); shot("panel_silences") }

    @Test fun exportSheet() {
        editor()
        rule.onNodeWithText("Export").performClick()
        rule.waitForIdle()
        captureScreenRoboImage("src/androidUnitTest/screenshots/export_sheet.png")
    }
}
