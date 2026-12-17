package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.clapchat.app.testing.AgentScenario
import app.clapchat.app.testing.Fixtures
import app.clapchat.app.testing.Fixtures.SECOND
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.TimelineOps
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Key moments of an agent's replay with the clock stopped (docs/AGENT-VISUALS.md §5.4). Times are from
 * the replay's first frame; goldens next to the editor's in src/androidUnitTest/screenshots.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h760dp-mdpi")
class AgentReplayScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) = rule.onRoot().captureRoboImage("src/androidUnitTest/screenshots/$name.png")

    private fun replay(vararg moments: Pair<Long, String>, start: Project = Fixtures.threeClips(), change: (Project) -> Project) {
        val scene = AgentScenario(rule, start)
        scene.open()
        scene.agent(change = change)
        var at = 32L
        for ((ms, name) in moments) {
            scene.advance(ms - at)
            at = ms
            shot(name)
        }
    }

    /** Three trims: the camera zooms out to frame them, then the edges slide in a wave and the track closes up. */
    @Test fun trimWave() = replay(460L to "agent_trim_wave") { p ->
        listOf("id1", "id2", "id3").fold(p) { q, id -> TimelineOps.trimClip(q, id, 0, 2 * SECOND + 500_000) }
    }

    /** One split: the ghost presses at the cut, then the blade line draws and the halves part. */
    @Test fun split() = replay(530L to "agent_split_ghost", 700L to "agent_split") { TimelineOps.split(it, 2 * SECOND) { "s1" } }

    /** A silence cut: the removed source shows as danger slivers that shrink in one wave. */
    @Test fun cutSlivers() = replay(390L to "agent_cut_slivers") { p ->
        TimelineOps.removeSourceRanges(p, "id1", listOf(SourceRange(1 * SECOND, 1 * SECOND + 600_000), SourceRange(2 * SECOND + 500_000, 3 * SECOND))) { "piece" }
    }

    /** A move: the tile lifts and flies above the track to its new slot. */
    @Test fun move() = replay(700L to "agent_move") { TimelineOps.moveClip(it, 2, 0) }

    /** A text and music added: their lanes open, the items grow from their start. */
    @Test fun lanes() = replay(950L to "agent_lanes") { p ->
        val withSong = p.copy(assets = p.assets + AssetRef("song", "Song.m4a", MediaKind.Audio, 20 * SECOND))
        TimelineOps.addText(TimelineOps.setMusic(withSong, "song") { "m1" }, "Hello", 1 * SECOND) { "t1" }
    }

    /** Twelve clips trimmed over 48 s: wider than the screen at the widest zoom, so the edge pill counts the rest. */
    @Test fun edgeIndicator() {
        val refs = (1..12).map { AssetRef("a$it", "a$it.mp4", MediaKind.Video, 4 * SECOND, 1920, 1080, true) }
        var n = 0
        val start = TimelineOps.addMedia(Project(id = "p1", name = "Long", createdAt = 0, updatedAt = 0, revision = 1), refs, id = { "id${++n}" })
        replay(520L to "agent_edge_indicator", start = start) { p -> (1..12).fold(p) { q, i -> TimelineOps.trimClip(q, "id$i", 0, 3 * SECOND) } }
    }

    /** After the replay: the summary chip with Undo, and the timeline drawing the new project. */
    @Test fun endChip() = replay(1_400L to "agent_end_chip") { TimelineOps.delete(it, "id2") }
}
