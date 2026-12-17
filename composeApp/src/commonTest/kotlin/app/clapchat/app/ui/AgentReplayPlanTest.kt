package app.clapchat.app.ui

import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.FilterEffect
import app.clapchat.shared.model.FilterLook
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.ProjectDiff
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.TransitionKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The replay's time budget (docs/AGENT-VISUALS.md §5.2), checked on plans built from real operations:
 * whatever the number of changes, the replay fits its cap and accounts for every change.
 */
class AgentReplayPlanTest {
    private val second = 1_000_000L
    private val view = ReplayView(playheadUs = 0, spanUs = 5 * second, maxSpanUs = 30 * second)

    /** [n] clips of 2 s cut from ten 60 s videos, ids c0…, and a text over each of the first few. */
    private fun base(n: Int): Project {
        val assets = (0 until 10).map { AssetRef("a$it", "a$it.mp4", MediaKind.Video, 60 * second, 1920, 1080, true) }
        val p = Project(id = "p", name = "Big", createdAt = 0, updatedAt = 0, revision = 1, assets = assets)
        var k = 0
        val withClips = TimelineOps.addMedia(p, (0 until n).map { assets[it % 10] }, id = { "c${k++}" })
        var out = withClips
        for (i in 0 until n) out = TimelineOps.trimClip(out, "c$i", (i / 10 % 25) * 2 * second, (i / 10 % 25) * 2 * second + 2 * second)
        return out
    }

    /** The twelve kinds of §5.2, each made by the operation the app or an agent would run. */
    private val kinds: List<Pair<String, (Project, String, Int) -> Project>> = listOf(
        "trim" to { p, id, _ -> TimelineOps.trimClip(p, id, clip(p, id).sourceInUs, clip(p, id).sourceOutUs - second / 2) },
        "speed" to { p, id, _ -> TimelineOps.setSpeed(p, id, 2.0) },
        "volume" to { p, id, _ -> TimelineOps.setVolume(p, id, 0.4) },
        "mute" to { p, id, _ -> TimelineOps.setMuted(p, id, true) },
        "transition" to { p, id, _ -> TimelineOps.setTransition(p, id, TransitionKind.Crossfade) },
        "filter" to { p, id, _ -> TimelineOps.setEffect(p, id, FilterEffect(FilterLook.Warm)) },
        "delete" to { p, id, _ -> TimelineOps.delete(p, id) },
        "duplicate" to { p, id, i -> TimelineOps.duplicate(p, id) { "d$i" } },
        "split" to { p, id, i -> TimelineOps.split(p, TimelineOps.clipStartUs(p, id)!! + second) { "s$i" } },
        "text" to { p, id, i -> TimelineOps.addText(p, "Hi", TimelineOps.clipStartUs(p, id)!!) { "t$i" } },
        "move" to { p, id, _ -> TimelineOps.moveClip(p, TimelineOps.clips(p).indexOfFirst { it.id == id }, 0) },
        "insert" to { p, id, i -> TimelineOps.addMedia(p, listOf(AssetRef("n$i", "n$i.mp4", MediaKind.Video, 3 * second, 1920, 1080, true)), id) { "i$i" } },
    )

    private fun clip(p: Project, id: String) = TimelineOps.clips(p).first { it.id == id }

    /** [n] changes spread round-robin over the first [groups] kinds, each on its own clip. */
    private fun edited(n: Int, groups: Int): Pair<Project, Project> {
        val old = base(maxOf(n, 12) + 12)
        var p = old
        for (i in 0 until n) {
            val (_, op) = kinds[i % groups]
            p = op(p, "c$i", i)
        }
        return old to p
    }

    private fun check(n: Int, groups: Int) {
        val (old, new) = edited(n, groups)
        val changes = ProjectDiff.diff(old, new)
        val grouped = ProjectDiff.group(changes, new, old)
        val plan = ReplayPlanner.plan(grouped, old, new, view)
        val what = "N=$n over $groups kinds (${grouped.size} groups)"

        val cap = ReplayBudget.capFor(grouped.size)
        assertTrue(plan.totalMs <= cap, "$what: ${plan.totalMs} ms over the cap $cap")
        assertTrue(plan.totalMs <= ReplayBudget.CAP_ANY_MS, what)
        if (grouped.size == 1) assertTrue(plan.totalMs <= 1_000, what)
        if (grouped.size <= 3) assertTrue(plan.totalMs <= 1_800, what)
        assertTrue(plan.beats.size <= 6, "$what: ${plan.beats.size} beats")
        assertTrue(plan.beats.all { it.animated.size <= 40 }, "$what: more than 40 animated items in a beat")
        assertTrue(plan.haptics.size <= 3, "$what: ${plan.haptics.size} haptics")

        // Every element ends by the total; no motion under 150 ms.
        for (b in plan.beats) {
            assertTrue(b.endMs <= plan.totalMs, what)
            assertTrue(b.motionMs >= 150, what)
            b.animated.forEach { assertTrue(it.startMs + it.motionMs <= plan.totalMs, what); assertTrue(it.motionMs >= 150, what) }
        }
        plan.slots.forEach { assertTrue(it.startMs + it.motionMs <= plan.totalMs, "$what: tile ${it.key} ends after the total") }
        plan.lanes.forEach { assertTrue(it.startMs + it.motionMs <= plan.totalMs, "$what: lane item ${it.id} ends after the total") }
        plan.haptics.forEach { assertTrue(it.atMs <= plan.totalMs, what) }

        // Every change is animated or counted: the beats account for the whole diff.
        assertEquals(changes.size, plan.changeCount, "$what: changes lost")
        assertEquals(changes.toSet(), plan.beats.flatMap { it.changes }.toSet(), what)

        // The main track: from exactly the old length to exactly the new one, never a negative or overshooting tile.
        assertEquals(TimelineOps.totalDurationUs(old), plan.totalAt(0f), "$what: the track does not start at the old length")
        assertEquals(TimelineOps.totalDurationUs(new), plan.totalAt(plan.totalMs.toFloat()), "$what: the track does not end at the new length")
        var t = 0f
        while (t <= plan.totalMs) {
            for (s in plan.slots) {
                val w = s.widthAt(t)
                assertTrue(w >= minOf(s.fromUs, s.toUs) && w <= maxOf(s.fromUs, s.toUs), "$what: tile ${s.key} at $t ms is $w, outside ${s.fromUs}..${s.toUs}")
            }
            assertEquals(plan.slots.sumOf { it.widthAt(t) }, plan.totalAt(t))
            t += 16.7f
        }
        // At the end the track is the new project, in order.
        assertEquals(TimelineOps.clips(new).map { it.id }, plan.slots.filter { it.widthAt(plan.totalMs.toFloat()) > 0 }.map { it.key }, what)

        // Deterministic: the same input gives the same plan.
        assertEquals(plan, ReplayPlanner.plan(grouped, old, new, view), "$what: not deterministic")
    }

    @Test fun CC_AI_12_oneChangeFitsTheBudget() = check(1, 1)
    @Test fun CC_AI_12_tenChangesInOneGroupFitTheBudget() = check(10, 1)
    @Test fun CC_AI_12_aHundredChangesInOneGroupFitTheBudget() = check(100, 1)
    @Test fun CC_AI_12_aThousandChangesInOneGroupFitTheBudget() = check(1000, 1)
    @Test fun CC_AI_12_changesOverThreeGroupsFitTheBudget() = listOf(10, 100, 1000).forEach { check(it, 3) }
    @Test fun CC_AI_12_changesOverSixGroupsFitTheBudget() = listOf(10, 100, 1000).forEach { check(it, 6) }
    @Test fun CC_AI_12_changesOverTwelveKindsFitTheBudget() = listOf(12, 100, 1000).forEach { check(it, 12) }

    @Test fun CC_AI_12_aThousandTrimsAnimateFortyAndCountTheRest() {
        val (old, new) = edited(1000, 1)
        // Zoomed in, only what the camera can frame moves on its own: about twenty 1.5 s tiles in 30 s.
        val near = ReplayPlanner.plan(old, new, view).beats.single()
        assertTrue(near.animated.size in 15..25, "${near.animated.size} animated")
        val wide = view.copy(maxSpanUs = 300 * second)
        val plan = ReplayPlanner.plan(old, new, wide)
        assertEquals(1, plan.beats.size)
        val b = plan.beats.single()
        assertEquals(40, b.animated.size)
        assertEquals(1000, b.itemIds.size)
        assertEquals(360, b.waveMs, "13 or more share a 360 ms wave")
        assertEquals(280 + 660, plan.totalMs, "camera, then one full beat")
        assertEquals(1000, b.counted(plan.totalMs.toFloat()))
        assertTrue(b.counted(b.startMs + b.waveMs / 2f) in 400..600, "the counter counts up with the wave")
        assertNotNull(plan.camera, "the affected range is wider than the screen")
        assertTrue(plan.camera!!.spanUs <= wide.maxSpanUs)
        assertTrue(plan.camera!!.rightCount > 0, "what is beyond the right edge is counted on its pill")
    }

    @Test fun CC_AI_12_beyondSixGroupsTheRestShareTheLastBeat() {
        val (old, new) = edited(24, 12)
        val grouped = ProjectDiff.group(ProjectDiff.diff(old, new), new, old)
        assertTrue(grouped.size > 6)
        val plan = ReplayPlanner.plan(grouped, old, new, view)
        assertEquals(6, plan.beats.size)
        assertTrue(plan.beats.last().label.matches(Regex("and \\d+ more changes")), plan.beats.last().label)
    }

    @Test fun CC_AI_12_beatsOverlapAtSixtyPercent() {
        val (old, new) = edited(2, 2)
        val plan = ReplayPlanner.plan(ProjectDiff.group(ProjectDiff.diff(old, new), new, old), old, new, view.copy(spanUs = 200 * second))
        val (a, b) = plan.beats
        assertEquals(a.startMs + (a.lengthMs * 0.6).toInt(), b.startMs - b.ghostMs)
        assertNull(plan.camera, "everything is on screen: no camera phase")
    }

    @Test fun CC_AI_12_theGhostComesOnlyForOneItemInASmallTurnAndGoesFirstOverBudget() {
        val old = base(12)
        val split = TimelineOps.split(old, 1 * second) { "s" }
        val one = ReplayPlanner.plan(old, split, view)
        assertNotNull(one.ghost, "a single split gets the ghost")
        assertEquals(ReplayBudget.GHOST_MS, one.beats.single().ghostMs)
        assertTrue(one.totalMs <= 1_000)

        val trims = (0 until 3).fold(old) { p, i -> TimelineOps.trimClip(p, "c$i", 0, second) }
        assertNull(ReplayPlanner.plan(old, trims, view).ghost, "never for a group of many")

        val three = TimelineOps.setSpeed(TimelineOps.delete(split, "c5"), "c7", 2.0)
        assertNull(ReplayPlanner.plan(old, three, view).ghost, "never in a turn of three groups")

        // Over a tight cap the ghost goes before any slot is scaled: 300 ms of motion plus a 30 ms wave fit 340 ms.
        val tight = ReplayPlanner.plan(ProjectDiff.group(ProjectDiff.diff(old, split), split, old), old, split, view, capMs = 340)
        assertNull(tight.ghost)
        assertEquals(ReplayBudget.MOTION_MS, tight.beats.single().motionMs)
    }

    @Test fun CC_AI_12_aCutStartsAsSliversOfTheOldClipAndClosesUp() {
        val old = base(4)
        val c = clip(old, "c1")
        var pieces = 0
        val cut = TimelineOps.removeSourceRanges(old, "c1", listOf(SourceRange(c.sourceInUs + 300_000, c.sourceInUs + 700_000), SourceRange(c.sourceInUs + 1_200_000, c.sourceInUs + 1_500_000))) { "p${pieces++}" }
        val plan = ReplayPlanner.plan(old, cut, view)
        val slivers = plan.slots.filter { it.role == SlotRole.Sliver }
        assertEquals(2, slivers.size)
        assertEquals(listOf(400_000L, 300_000L), slivers.map { it.fromUs })
        assertEquals(TimelineOps.totalDurationUs(old), plan.totalAt(0f))
        assertEquals(TimelineOps.totalDurationUs(cut), plan.totalAt(plan.totalMs.toFloat()))
    }

    @Test fun CC_AI_12_aMoveLiftsOutOfItsOldSlotAndOpensTheNew() {
        val old = base(5)
        val moved = TimelineOps.moveClip(old, 3, 0)
        val plan = ReplayPlanner.plan(old, moved, view)
        val from = plan.slots.single { it.key == "from:c3" }
        val to = plan.slots.single { it.key == "c3" }
        assertEquals(2 * second, from.fromUs); assertEquals(0, from.toUs)
        assertEquals(0, to.fromUs); assertEquals(2 * second, to.toUs)
        assertEquals(listOf("c3", "c0", "c1", "c2", "from:c3", "c4"), plan.slots.map { it.key })
    }

    @Test fun CC_AI_12_theReplayFromTheChatNeverBuzzes() {
        val old = base(4)
        val split = TimelineOps.split(old, 1 * second) { "s" }
        assertTrue(ReplayPlanner.plan(old, split, view).haptics.isNotEmpty())
        assertTrue(ReplayPlanner.plan(old, split, view, fromChat = true).haptics.isEmpty())
    }

    @Test fun CC_AI_12_thePlayheadStaysOnTheSamePicture() {
        val old = base(4) // four 2 s clips
        // A delete before the playhead: same clip, same offset, 2 s earlier.
        assertEquals(4 * second + 500_000, ReplayPlanner.mapPlayhead(old, TimelineOps.delete(old, "c0"), 6 * second + 500_000))
        // The clip under the playhead goes: the start of the next one.
        assertEquals(4 * second, ReplayPlanner.mapPlayhead(old, TimelineOps.delete(old, "c2"), 5 * second))
        // A split under the playhead: the same frame, now in the second piece.
        val split = TimelineOps.split(old, 3 * second) { "s" }
        assertEquals(3 * second + 500_000, ReplayPlanner.mapPlayhead(old, split, 3 * second + 500_000))
        // A start trim of the clip under it: the same source frame.
        val c1 = clip(old, "c1")
        val trimmed = TimelineOps.trimClip(old, "c1", c1.sourceInUs + 500_000, c1.sourceOutUs)
        assertEquals(3 * second, ReplayPlanner.mapPlayhead(old, trimmed, 3 * second + 500_000))
        // And the drawn playhead travels there continuously, from where it was.
        val plan = ReplayPlanner.plan(old, TimelineOps.delete(old, "c0"), view.copy(playheadUs = 6 * second + 500_000))
        assertEquals(6 * second + 500_000, plan.playheadAt(0f))
        assertEquals(4 * second + 500_000, plan.playheadAt(plan.totalMs.toFloat()))
    }

    @Test fun CC_AI_12_theChipCountsUpInItsLabel() {
        assertEquals("Shortened 7 clips · \u221222 s", counting("Shortened 47 clips · \u221222 s", 47, 7))
        assertEquals("Shortened 47 clips", counting("Shortened 47 clips", 47, 47))
        assertEquals("Trimmed clip", counting("Trimmed clip", 1, 0))
    }
}
