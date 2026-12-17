package app.clapchat.app.testing

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import app.clapchat.app.AppModel
import app.clapchat.app.ui.TestTags
import app.clapchat.shared.model.Project

/**
 * Drives the editor like a finger would. Positions on the timeline follow its drawing: a fixed
 * playhead in the middle, 72 dp per second at the start, the main lane under a 22 dp ruler and each
 * secondary lane in a 48 dp band (see Timeline.kt).
 */
class EditorRobot(val rule: ComposeContentTestRule, val platform: FakePlatform, val projectId: String) {
    val work = VirtualWork(rule)
    val app = AppModel(platform, work.dispatcher)
    val haptics = RecordingHaptics()
    private val density get() = rule.density
    private fun dp(v: Float) = with(density) { v.dp.toPx() }

    val pxPerSecond get() = dp(72f)
    val mainLaneY get() = dp(22f + 30f)
    /** Centre of the [index]th lane under the main one (overlays, texts, captions, music, in that order). */
    fun laneY(index: Int) = dp(22f + 60f + 6f + 48f * index + 24f)

    fun open(project: Project) = rule.setEditor(app, project, haptics)

    /** The project as the editor last stored it on the phone. */
    val project: Project get() = work.also { it.settle() }.let { platform.savedProject(projectId) }

    fun timeline(): SemanticsNodeInteraction = rule.onNodeWithTag(TestTags.TIMELINE)
    fun preview(): SemanticsNodeInteraction = rule.onNodeWithTag(TestTags.PREVIEW)

    /** X on the timeline of timeline time [us] while the playhead is at [playheadUs]. */
    fun TouchInjectionScope.xAt(us: Long, playheadUs: Long = 0) = centerX + (us - playheadUs) / 1_000_000f * pxPerSecond

    fun tapClipAt(us: Long, playheadUs: Long = 0) = timeline().performTouchInput { click(Offset(xAt(us, playheadUs), mainLaneY)) }

    /** Drags the timeline by [dx] slowly enough that it does not fling. */
    fun scrubBy(dx: Float, y: Float = mainLaneY, from: Float? = null) = timeline().performTouchInput {
        val start = Offset(from ?: (centerX + if (dx < 0) 120f else -120f), y)
        down(start)
        val steps = 12
        repeat(steps) { moveBy(Offset(dx / steps, 0f), delayMillis = 40) }
        // Held still for a moment before lifting: no fling.
        advanceEventTime(300)
        up()
    }

    /** Taps a tool of the bottom row, scrolling the row to it first as a finger would. */
    fun tool(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    fun idle() = work.settle()

    /** Fetches the server's info (and so its tools), as the project list does before the editor opens. */
    fun connect() {
        app.refreshProjects()
        work.awaitUntil(what = "the server info") { app.info.value != null }
    }

    /** Lets virtual time pass until an edit made by background work (a server tool, a save) to reach the stored project. */
    fun awaitProject(condition: (Project) -> Boolean) = work.awaitUntil(what = "the stored project") { condition(project) }
}
