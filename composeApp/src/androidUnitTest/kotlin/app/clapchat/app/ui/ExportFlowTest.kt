package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.shared.api.ExportPreset
import app.clapchat.shared.model.AspectFormat
import app.clapchat.shared.model.Project
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Export rows of the feature map: the sheet, the request the server gets, the file in the gallery. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class ExportFlowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = FakeServer()
    private val platform = FakePlatform(server)

    private fun openExport(project: Project): EditorRobot {
        server.projects[project.id] = project
        val robot = EditorRobot(rule, platform, project.id)
        robot.connect()
        robot.open(project)
        rule.onNodeWithText("Export").performClick()
        return robot
    }

    private fun exportWith(preset: ExportPreset?) {
        val robot = openExport(Fixtures.threeClips())
        preset?.let { rule.onNodeWithText(it.label).performScrollTo().performClick() }
        finishExport(robot)
    }

    private fun finishExport(robot: EditorRobot) {
        rule.onNodeWithText("Export video").performClick()
        robot.work.awaitUntil(what = "the export in the gallery") { platform.gallery.isNotEmpty() }
        robot.work.awaitUntil(what = "the saved notice") { runCatching { rule.onNodeWithText("Saved to your gallery").assertExists() }.isSuccess }
    }

    @Test fun CC_EXPORT_05_theRenderedFileIsSavedToTheGallery() {
        exportWith(null)
        assertEquals(ExportPreset.Social.request, server.exportRequests.single())
        assertContentEquals(server.exportBytes, platform.gallery.values.single())
    }

    @Test fun CC_EXPORT_06_openShowsTheSavedVideo() {
        exportWith(null)
        rule.onNodeWithText("Open").performClick()
        assertEquals(listOf(platform.gallery.keys.single()), platform.opened)
    }

    @Test fun CC_EXPORT_01_smallPresetAsksFor720p() {
        exportWith(ExportPreset.Small)
        assertEquals(720, server.exportRequests.single().shortSide)
    }

    @Test fun CC_EXPORT_03_4KFootageOffers4KWithTheActualOutputSize() {
        val preset = ExportPreset.FourK
        server.maxExportShortSide = preset.request.shortSide
        val robot = openExport(Fixtures.three4KClips().copy(format = AspectFormat.ThreeFour))
        rule.onNodeWithText(preset.label).performScrollTo().performClick()
        rule.onNodeWithText("2160 × 2880").assertExists()
        finishExport(robot)
        assertEquals(preset.request, server.exportRequests.single())
    }

    @Test fun CC_EXPORT_03_hdFootageHides4KEvenWithACapableServer() {
        server.maxExportShortSide = ExportPreset.FourK.request.shortSide
        openExport(Fixtures.threeClips())
        rule.onNodeWithText("Export video").assertExists()
        rule.onNodeWithText(ExportPreset.FourK.label).assertDoesNotExist()
    }

    @Test fun CC_EXPORT_03_anOldServerDoesNotOffer4KFor4KFootage() {
        openExport(Fixtures.three4KClips())
        rule.onNodeWithText("Export video").assertExists()
        rule.onNodeWithText(ExportPreset.FourK.label).assertDoesNotExist()
    }

    @Test fun CC_EXPORT_02_smoothPresetAsksFor60Fps() {
        exportWith(ExportPreset.Smooth)
        assertEquals(60, server.exportRequests.single().fps)
        assertEquals(1080, server.exportRequests.single().shortSide)
    }

    @Test fun CC_EXPORT_07_messagingPresetAsksForAFileUnder16Mb() {
        exportWith(ExportPreset.Messaging)
        assertEquals(15_000_000, server.exportRequests.single().targetSizeBytes)
    }
}
