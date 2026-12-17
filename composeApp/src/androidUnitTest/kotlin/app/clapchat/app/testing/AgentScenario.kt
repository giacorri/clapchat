package app.clapchat.app.testing

import androidx.compose.ui.test.junit4.ComposeContentTestRule
import app.clapchat.app.EditorModel
import app.clapchat.app.EditorSessions
import app.clapchat.app.ui.TimelineShows
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.TimelineOps

/**
 * The editor open on [start] while an agent edits the same project on the (fake) server, with the clock
 * driven by hand so every moment of a replay can be checked or photographed.
 */
class AgentScenario(val rule: ComposeContentTestRule, val start: Project = Fixtures.threeClips()) {
    val server = FakeServer().also { it.projects[start.id] = start }
    val robot = EditorRobot(rule, FakePlatform(server), start.id)

    fun open() {
        robot.connect()
        rule.mainClock.autoAdvance = false
        robot.open(start)
        // The editor's first check against the server (background work, on the virtual dispatcher): the copy
        // is confirmed before the agent writes, so the agent's edit is a turn and not a newer copy adopted.
        robot.work.settle()
        advance(3_000)
    }

    fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms)

    /** An agent over MCP writes [change]; the editor's poll brings it in, and the replay starts. */
    fun agent(turnId: String = "turn-x", change: (Project) -> Project) {
        val written = synchronized(server) {
            val p = server.projects.getValue(start.id)
            change(p).copy(revision = p.revision + 1).also { server.projects[start.id] = it; server.logAgentWrite(start.id, it.revision, turnId) }
        }
        // The poll and the replay's planning run on the app's virtual dispatcher: let its time pass, then
        // run the planning the new revision started, so the replay's first frame is the next one.
        robot.work.awaitUntil(what = "the agent's revision") { robot.project.revision == written.revision }
        robot.work.settle()
        advance(32)
        robot.work.settle()
    }

    /** The clip ids the timeline draws from the project; empty while a replay draws instead. */
    fun drawn(): List<String> = robot.timeline().fetchSemanticsNode().config[TimelineShows]
    fun clipIds(p: Project = robot.project) = TimelineOps.clips(p).map { it.id }
    /** The open editor (the same live one the screen uses). */
    fun model(): EditorModel = EditorSessions.open(robot.app, robot.project)
}
