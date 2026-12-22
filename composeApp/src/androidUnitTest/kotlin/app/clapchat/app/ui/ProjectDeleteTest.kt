package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.AppModel
import app.clapchat.app.UNDO_DELETE_MS
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.closeEditorSessions
import app.clapchat.app.testing.initComposeResources
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Deleting projects from the list: what is deleted stays deleted, whatever is done during the undo window. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class ProjectDeleteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val time = TestCoroutineScheduler()
    private val server = FakeServer()
    private lateinit var app: AppModel

    @Before fun openTheList() {
        for (name in listOf("Alpha", "Beta", "Gamma")) server.projects[name] = Fixtures.threeClips().copy(id = name, name = name)
        app = AppModel(FakePlatform(server), UnconfinedTestDispatcher(time))
        initComposeResources()
        closeEditorSessions()
        rule.setContent { App(app, backHandler = { _, _ -> }) }
        rule.waitForIdle()
    }

    private fun delete(name: String) {
        rule.onNodeWithText(name).performTouchInput { longClick() }
        rule.onNodeWithText("Delete").performClick()
        rule.onNodeWithText(name).assertDoesNotExist()
    }

    private fun pass(ms: Long) { time.advanceTimeBy(ms); time.runCurrent(); rule.waitForIdle() }

    @Test fun deletingTwoInARowDeletesBoth() {
        delete("Alpha")
        pass(1_000)
        delete("Beta")
        rule.onNodeWithText("Alpha").assertDoesNotExist()
        pass(UNDO_DELETE_MS)
        assertEquals(setOf("Gamma"), server.projects.keys)
        rule.onNodeWithText("Alpha").assertDoesNotExist()
        rule.onNodeWithText("Beta").assertDoesNotExist()
        rule.onNodeWithText("Gamma").assertExists()
    }

    @Test fun leavingTheListKeepsTheDeletion() {
        delete("Alpha")
        rule.onNodeWithContentDescription("Settings").performClick()
        pass(UNDO_DELETE_MS)
        assertEquals(setOf("Beta", "Gamma"), server.projects.keys)
    }

    @Test fun undoKeepsTheProject() {
        delete("Alpha")
        rule.onNodeWithText("Undo").performClick()
        pass(UNDO_DELETE_MS * 2)
        assertEquals(setOf("Alpha", "Beta", "Gamma"), server.projects.keys)
        rule.onNodeWithText("Alpha").assertExists()
    }

    @Test fun aRefusedDeletionBringsTheProjectBackAndSaysSo() {
        server.deleteDown = true
        delete("Alpha")
        pass(UNDO_DELETE_MS)
        rule.onNodeWithText("Alpha").assertExists()
        assertNotNull(app.listError.value)
    }
}
