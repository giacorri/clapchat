package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.AppModel
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.closeEditorSessions
import app.clapchat.app.testing.initComposeResources
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The whole app across an activity recreation (rotation, dark mode): the open editor stays open. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class AppRestoreTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun CC_GEST_13_theEditorSurvivesRecreation() {
        val server = FakeServer()
        val project = Fixtures.threeClips()
        server.projects[project.id] = project
        val app = AppModel(FakePlatform(server), Dispatchers.Unconfined)
        initComposeResources()
        closeEditorSessions()
        val restore = StateRestorationTester(rule)
        restore.setContent { App(app, backHandler = { _, _ -> }) }
        rule.waitForIdle()
        rule.onNodeWithText("Holiday").assertExists()
        rule.onNodeWithText("Holiday").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.TIMELINE).assertExists()

        restore.emulateSavedInstanceStateRestore()

        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.TIMELINE).assertExists()
        rule.onNodeWithTag(TestTags.TIMELINE).assertIsDisplayed()
        rule.onNodeWithText("Holiday").assertIsDisplayed()
    }
}
