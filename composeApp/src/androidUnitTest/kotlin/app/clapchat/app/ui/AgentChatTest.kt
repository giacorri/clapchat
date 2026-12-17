package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.AppModel
import app.clapchat.app.VoiceStart
import app.clapchat.app.testing.EditorRobot
import app.clapchat.app.testing.FakePlatform
import app.clapchat.app.testing.FakeServer
import app.clapchat.app.testing.VirtualWork
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.closeEditorSessions
import app.clapchat.app.testing.initComposeResources
import app.clapchat.shared.api.AgentStatus
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.model.TimelineOps
import io.ktor.http.HttpStatusCode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CC-AI-11, the agent that edits for you: the chat sheet from the editor's Agent button, against an
 * in-memory server that streams a scripted turn and writes its edits as server revisions.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class AgentChatTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val server = FakeServer()
    private val platform = FakePlatform(server)

    /** The background work of the test in progress: the robot's, or one made for a bare panel. */
    private lateinit var work: VirtualWork

    private fun chat(): EditorRobot {
        val project = Fixtures.threeClips()
        server.projects[project.id] = project
        val robot = EditorRobot(rule, platform, project.id)
        work = robot.work
        robot.connect()
        robot.open(project)
        robot.tool("Agent")
        loaded()
        return robot
    }

    /** The sheet has the server's answer: until then the input is off, as on a phone. */
    private fun loaded() = work.awaitUntil(what = "the chat loaded") {
        rule.onAllNodesWithText("Connecting to the agent", substring = true).fetchSemanticsNodes().isEmpty()
    }

    private fun shows(text: String) =
        work.awaitUntil(what = "\"$text\" on screen") { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun CC_AI_11_aMessageEditsTheTimelineAndTheAnswerCountsItsChanges() {
        val first = TimelineOps.clips(Fixtures.threeClips()).first().id
        server.agentEdits = listOf("set_clip_speed" to { p -> TimelineOps.setSpeed(p, first, 2.0) })
        server.agentReply = "The first clip now plays twice as fast."
        val robot = chat()
        shows("Ask for an edit")
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("Speed up the first clip")
        rule.onNodeWithContentDescription("Send").performClick()
        shows("The first clip now plays twice as fast.")
        shows("1 change")
        assertEquals(listOf("Speed up the first clip"), server.agentMessages)
        rule.onNodeWithText("Speed up the first clip").assertExists()
        rule.onNodeWithTag(ChatTags.replay("turn1")).assertExists()
        // The editor picks the agent's revision up from the server like any other editor's.
        robot.awaitProject { TimelineOps.clips(it).first().speed == 2.0 }
    }

    @Test fun CC_AI_11_aSuggestionIsSentWithOneTap() {
        chat()
        shows("Try")
        rule.onNodeWithText("Add a crossfade between all the clips").performClick()
        work.awaitUntil(what = "the message on the server") { server.agentMessages.isNotEmpty() }
        assertEquals(listOf("Add a crossfade between all the clips"), server.agentMessages)
        shows("Done.")
    }

    @Test fun CC_AI_11_withoutAnAgentTheSheetSaysHowToSetOneUp() {
        server.agentStatus = AgentStatus(null, false, "No agent is set up on the server yet. On the server machine, log in once with `codex login`.")
        chat()
        shows("The agent is not set up yet")
        shows("log in once with `codex login`")
        shows("/mcp")
        rule.onNodeWithTag(ChatTags.INPUT).assertIsNotEnabled()
    }

    @Test fun CC_AI_11_aRefusedMessageIsSaidPlainly() {
        server.agentRefusal = HttpStatusCode.Conflict to ApiError(ErrorCodes.AGENT_BUSY, "The agent is still working on your last message.")
        chat()
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("Again")
        rule.onNodeWithContentDescription("Send").performClick()
        shows("The agent is still working on your last message.")
        work.settle()
        rule.onNodeWithText("Again").assertDoesNotExist()
    }

    @Test fun CC_AI_11_aTurnThatStopsEarlySaysWhereItStopped() {
        server.agentEdits = listOf("delete_item" to { p -> TimelineOps.delete(p, TimelineOps.clips(p).last().id) })
        server.agentReply = ""
        server.agentFailure = "Stopped after 1 change: The agent took longer than 300 s and was stopped"
        chat()
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("Cut everything boring")
        rule.onNodeWithContentDescription("Send").performClick()
        shows("Stopped after 1 change")
        shows("1 change")
    }

    @Test fun CC_AI_11_holdToTalkSendsTheRecording() {
        chat()
        rule.onNodeWithTag(ChatTags.MIC).performTouchInput { down(center); advanceEventTime(900); up() }
        work.awaitUntil(what = "the recording on the server") { server.voiceUploads.isNotEmpty() }
        assertEquals(2048, server.voiceUploads.single().first)
        assertTrue(server.voiceUploads.single().second.startsWith("audio/mp4"))
        shows("make it shorter")
        shows("Done.")
    }

    @Test fun CC_AI_11_aTapOnTheMicSaysToHoldIt() {
        chat()
        rule.onNodeWithTag(ChatTags.MIC).performTouchInput { down(center); advanceEventTime(60); up() }
        shows("Hold the button while you speak")
        assertTrue(server.voiceUploads.isEmpty())
        assertEquals(1, platform.recorder.cancelled)
    }

    @Test fun CC_AI_11_aDeniedMicrophoneOffersTheSettings() {
        platform.recorder.next = VoiceStart.Denied
        chat()
        rule.onNodeWithTag(ChatTags.MIC).performTouchInput { down(center); advanceEventTime(600); up() }
        shows("Voice messages need the microphone")
        rule.onNodeWithText("Open settings").assertExists()
    }

    @Test fun CC_AI_11_replayHandsTheTurnToTheEditor() {
        initComposeResources()
        closeEditorSessions()
        server.projects["p1"] = Fixtures.threeClips()
        server.agentEdits = listOf("set_format" to { p -> p })
        work = VirtualWork(rule)
        val app = AppModel(platform, work.dispatcher)
        val replayed = mutableListOf<String>()
        rule.setContent { ClapchatTheme { ChatPanel(app, "p1", onReplay = { replayed += it }) } }
        shows("Ask for an edit")
        rule.onNodeWithTag(ChatTags.INPUT).performTextInput("Square please")
        rule.onNodeWithContentDescription("Send").performClick()
        work.awaitUntil(what = "the Replay button") { rule.onAllNodesWithTag(ChatTags.replay("turn1")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(ChatTags.replay("turn1")).performClick()
        assertEquals(listOf("turn1"), replayed)
    }

    @Test fun CC_AI_11_offlineSaysWhatToDo() {
        initComposeResources()
        closeEditorSessions()
        work = VirtualWork(rule)
        val app = AppModel(FakePlatform(null), work.dispatcher)
        rule.setContent { ClapchatTheme { ChatPanel(app, "p1", onReplay = {}) } }
        shows("No connection to your server")
        rule.onNodeWithText("Try again").assertExists()
    }

}
