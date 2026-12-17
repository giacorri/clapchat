package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.AgentScenario
import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.api.TurnState
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.Project
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An agent edits the project on the server while the editor is open (docs/AGENT-VISUALS.md §5.3): the
 * edit replays on the timeline over the new state, a touch skips it, the chat's Replay plays it again,
 * and the setting turns it off. The clock is driven by hand so every moment of the replay can be checked.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class AgentReplayTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val scene = AgentScenario(rule)
    private val robot = scene.robot
    private fun open() = scene.open()
    private fun advance(ms: Long) = scene.advance(ms)
    private fun agent(change: (Project) -> Project) = scene.agent(change = change)
    private fun drawn() = scene.drawn()
    private fun clipIds() = scene.clipIds()
    private fun model() = scene.model()

    @Test fun CC_AI_12_anAgentsEditReplaysAndEndsOnTheNewProject() {
        open()
        agent { TimelineOps.delete(it, "id1") }
        assertEquals(listOf("id2", "id3"), clipIds(), "the model is never late: the edit is the state at once")
        assertEquals(emptyList(), drawn(), "the replay draws instead of the project")
        rule.onNodeWithTag(TestTags.AGENT_CHIP).assertExists()
        rule.onNodeWithText("Agent · Deleted clip").assertExists()
        advance(1_400) // the plan (≤ 1 s for one group) and the camera's way back
        assertEquals(listOf("id2", "id3"), drawn(), "at the end the timeline draws the new project")
        rule.onNodeWithText("Agent · Deleted clip").assertExists() // the end chip stays for its 4 s
    }

    @Test fun CC_AI_12_aTapMidReplaySkipsItAndLandsOnTheNewState() {
        open()
        agent { TimelineOps.delete(it, "id1") }
        advance(200)
        assertEquals(emptyList(), drawn())
        // A tap at 1 s: id1 was there before the agent, id2 is there now.
        robot.timeline().performTouchInput { click(Offset(centerX + 1f * robot.pxPerSecond, robot.mainLaneY)) }
        advance(150)
        assertEquals(listOf("id2", "id3"), drawn(), "150 ms later the end state is drawn")
        assertEquals("id2", rule.runOnIdle { model().state.value.selectedId }, "the tap selected what is there now, not what the replay showed")
    }

    @Test fun CC_AI_12_replayFromTheChatPlaysTheTurnAgainAndEndsOnTheCurrentState() {
        open()
        agent { TimelineOps.setSpeed(it, "id2", 2.0) }
        advance(2_000)
        val turn = rule.runOnIdle { model().state.value.agent!!.turn }
        // The user deletes a clip after the turn: the replay is honest about what is there now.
        rule.runOnIdle { model().edit { TimelineOps.delete(it, "id3") } }
        advance(100)
        val ticks = robot.haptics.ticks.size
        assertTrue(rule.runOnIdle { model().replay(turn) })
        robot.work.settle() // the replay is planned on the app's (virtual) background dispatcher
        advance(32)
        assertEquals(emptyList(), drawn(), "the turn plays again")
        advance(1_500)
        assertEquals(listOf("id1", "id2"), drawn(), "it ends on the current project")
        assertEquals(ticks, robot.haptics.ticks.size, "a replay from the chat never buzzes")
        assertEquals(false, rule.runOnIdle { model().replay(turn + 99) }, "an unknown turn is refused")
    }

    @Test fun CC_AI_12_theChatsReplayButtonPlaysThatTurnOnTheTimeline() {
        open()
        scene.agent(turnId = "turn7") { TimelineOps.delete(it, "id1") }
        advance(2_000)
        // The chat as the server keeps it: the agent's line of that turn, with its one change.
        scene.server.agentLines.getOrPut(scene.start.id) { mutableListOf() } +=
            ChatLine("a7", ChatRole.Agent, "Removed the first clip.", 0, "turn7", TurnState.Done, edits = 1)
        robot.tool("Agent")
        // The sheet slides up on the (paused) frame clock while the chat loads on the virtual dispatcher.
        var waited = 0
        while (rule.onAllNodesWithTag(ChatTags.replay("turn7")).fetchSemanticsNodes().isEmpty() && waited < 2_000) {
            advance(100)
            robot.work.elapse(100)
            waited += 100
        }
        rule.onNodeWithTag(ChatTags.replay("turn7")).assertExists()
        rule.onNodeWithTag(ChatTags.replay("turn7")).performClick()
        robot.work.settle() // the change log is read and the replay planned on the app's background dispatcher
        advance(400) // the sheet goes down
        assertEquals(0, rule.onAllNodesWithTag(ChatTags.replay("turn7")).fetchSemanticsNodes().size, "the chat closed so the timeline shows")
        assertEquals(emptyList(), drawn(), "the turn plays again on the timeline")
        advance(1_500)
        assertEquals(listOf("id2", "id3"), drawn())
        rule.runOnIdle { model().replayChatTurn("turn-never") }
        robot.work.settle()
        assertEquals("This turn is too old to replay.", rule.runOnIdle { model().state.value.notice }, "a turn the editor never saw says so")
    }

    @Test fun CC_AI_12_withTheSettingOffTheEditAppliesAtOnceAndTheChipStays() {
        robot.app.setShowAgentActions(false)
        open()
        agent { TimelineOps.delete(it, "id1") }
        advance(16)
        assertEquals(listOf("id2", "id3"), drawn(), "no replay frames: the state is drawn at once")
        rule.onNodeWithText("Agent · Deleted clip").assertExists()
        assertEquals("false", robot.platform.readFile("show-agent-actions.txt"), "the setting is kept on the phone")
    }

    @Test fun CC_AI_12_thePlayheadStaysOnTheSamePictureWhenAnEarlierClipGoes() {
        open()
        // Scrub to 9 s: 1 s into id3.
        robot.scrubBy(-9f * robot.pxPerSecond)
        advance(500)
        rule.onNodeWithText("0:09.0 / 0:12.0").assertExists()
        agent { TimelineOps.delete(it, "id1") }
        advance(1_400)
        rule.onNodeWithText("0:05.0 / 0:08.0").assertExists()
    }
}
