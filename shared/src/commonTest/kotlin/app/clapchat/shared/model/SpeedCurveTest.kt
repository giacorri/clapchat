package app.clapchat.shared.model

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpeedCurveTest {
    private val video = AssetRef("v", "clip.mp4", MediaKind.Video, 20_000_000, 1920, 1080, hasAudio = true)
    private fun project(): Project {
        var n = 0
        return TimelineOps.insertClip(Project(id = "p", name = "P", createdAt = 0, updatedAt = 0), video, sourceOutUs = 8_000_000, id = { "c${n++}" })
    }
    private fun clip(p: Project, i: Int = 0) = TimelineOps.clips(p)[i]
    private fun curved(preset: SpeedPreset = SpeedPreset.Montage) = project().let { p -> TimelineOps.setSpeedCurve(p, clip(p).id, preset.curve(0, 8_000_000)) }
    private fun near(a: Long, b: Long, byUs: Long = 3) = assertTrue(abs(a - b) <= byUs, "$a is not $b")

    @Test fun CC_EDIT_05_aCurvePresetGivesTheClipTheLengthItsSpeedsAddUpTo() {
        // Two flat stretches and nothing else: 4 s at 2x and 4 s at 0.5x, but for a glide of 1 ms.
        val p = project()
        val steps = SpeedCurve(listOf(SpeedPoint(0, 2.0), SpeedPoint(3_999_500, 2.0), SpeedPoint(4_000_500, 0.5), SpeedPoint(8_000_000, 0.5)))
        near(clip(TimelineOps.setSpeedCurve(p, clip(p).id, steps)).durationUs, 10_000_000, 1_000)
        SpeedPreset.entries.forEach { preset ->
            val c = clip(curved(preset))
            // The same integral, summed a thousandth at a time.
            val summed = (0 until 8_000).sumOf { 1_000.0 / c.speedCurve!!.speedAt(it * 1_000L + 500) }
            near(c.durationUs, summed.toLong(), c.durationUs / 1_000)
        }
    }

    @Test fun CC_EDIT_05_timelineAndSourceMapOneOntoTheOtherAllAlong() {
        val c = clip(curved(SpeedPreset.Bullet))
        var before = -1L
        for (at in 0..c.durationUs step 10_000) {
            val source = c.sourceAt(at)
            assertTrue(source > before); before = source
            near(c.localAt(source), at, 10)
        }
        near(c.sourceAt(c.durationUs), c.sourceOutUs, 10)
    }

    @Test fun CC_EDIT_05_trimmingAndSplittingLeaveEveryMomentAtItsSpeed() {
        val p = curved()
        val whole = clip(p)
        val trimmed = clip(TimelineOps.trimClip(p, whole.id, 2_000_000, 7_000_000))
        near(trimmed.durationUs, whole.localAt(7_000_000) - whole.localAt(2_000_000))
        val split = TimelineOps.split(p, 1_700_000) { "b" }
        val (a, b) = TimelineOps.clips(split)
        near(a.durationUs, 1_700_000); near(a.durationUs + b.durationUs, whole.durationUs)
        near(b.sourceAt(1_000_000), whole.sourceAt(2_700_000), 10)
        // Back out to the full clip: nothing of the curve was lost on the way.
        assertEquals(whole, clip(TimelineOps.trimClip(TimelineOps.trimClip(p, whole.id, 2_000_000, 7_000_000), whole.id, 0, 8_000_000)))
    }

    @Test fun CC_EDIT_05_aVeryFastClipKeepsTheShortestLength() {
        val p = project().let { TimelineOps.trimClip(it, clip(it).id, 0, 500_000) }
        val c = clip(TimelineOps.setSpeedCurve(p, clip(p).id, SpeedCurve.flat(0, 500_000, 10.0)))
        assertTrue(c.durationUs >= Limits.MIN_CLIP_US)
        val t = clip(TimelineOps.trimClip(curved(SpeedPreset.Bullet), "c0", 7_999_000, 8_000_000))
        assertTrue(t.durationUs >= Limits.MIN_CLIP_US - 2, "${t.durationUs}")
    }

    @Test fun CC_EDIT_05_aSoundTakenOutFollowsTheSameCurveAndSplitsWithIt() {
        val p = TimelineOps.extractAudio(curved(), "c0") { "s" }
        val s = TimelineOps.sounds(p).single()
        assertEquals(clip(p).speedCurve, s.speedCurve)
        assertEquals(clip(p).durationUs, s.durationUs)
        val (a, b) = TimelineOps.sounds(TimelineOps.splitSound(p, "s", 2_000_000) { "s2" }).sortedBy { it.startUs }
        near(a.durationUs, 2_000_000); near(a.durationUs + b.durationUs, s.durationUs)
    }

    @Test fun CC_EDIT_05_oneSpeedTakesTheCurveAwayAndPhotosNeverHaveOne() {
        val p = curved()
        clip(TimelineOps.setSpeed(p, "c0", 2.0)).let { assertNull(it.speedCurve); assertEquals(2.0, it.speed) }
        clip(TimelineOps.setSpeedCurve(p, "c0", null)).let { assertNull(it.speedCurve); assertEquals(8_000_000, it.durationUs) }
        val photo = TimelineOps.insertClip(Project(id = "p", name = "P", createdAt = 0, updatedAt = 0), AssetRef("i", "i.jpg", MediaKind.Image, 0)) { "i" }
        assertEquals(photo, TimelineOps.setSpeedCurve(photo, "i", SpeedPreset.Hero.curve(0, 3_000_000)))
    }

    @Test fun CC_EDIT_05_aCopyOfTheMediaKeepsTheShapeAndABakedOneDropsIt() {
        val p = curved()
        val reversed = video.copy(id = "r", durationUs = 8_000_000)
        val moved = clip(TimelineOps.replaceClipMedia(TimelineOps.trimClip(p, "c0", 1_000_000, 8_000_000), "c0", reversed, 0, 7_000_000))
        near(moved.speedCurve!!.points.first().atUs, -1_000_000)
        near(moved.durationUs, clip(TimelineOps.trimClip(p, "c0", 1_000_000, 8_000_000)).durationUs)
        assertNull(clip(TimelineOps.replaceClipMedia(p, "c0", reversed, 0, 8_000_000, speed = 1.0)).speedCurve)
    }

    @Test fun CC_EDIT_05_CC_EDIT_07_reversingAClipTurnsItsCurveRoundWithThePicture() {
        val slowAt3 = SpeedCurve(listOf(SpeedPoint(0, 1.0), SpeedPoint(3_000_000, 0.25), SpeedPoint(4_000_000, 2.0), SpeedPoint(8_000_000, 1.0)))
        val p = TimelineOps.setSpeedCurve(curved(), "c0", slowAt3)
        fun reversed(q: Project, id: String) = TimelineOps.applyTool(q, app.clapchat.shared.api.ToolRequest(ToolKind.Reverse, clipId = "c0"),
            app.clapchat.shared.api.ToolResult(asset = video.copy(id = id, durationUs = 8_000_000), sourceInUs = 0, sourceOutUs = 8_000_000))
        val once = reversed(p, "r")
        assertEquals(listOf(0L to 1.0, 4_000_000L to 2.0, 5_000_000L to 0.25, 8_000_000L to 1.0), clip(once).speedCurve!!.points.map { it.atUs to it.speed })
        near(clip(once).durationUs, clip(p).durationUs)
        assertEquals(slowAt3.points, clip(reversed(once, "v")).speedCurve!!.points)
    }

    @Test fun CC_EDIT_05_pointsAreAddedMovedAndRemovedWithinTheirPlace() {
        val c = SpeedPreset.Hero.curve(0, 8_000_000)
        val more = assertNotNull(c.withPoint(1_200_000))
        assertEquals(c.points.size + 1, more.points.size)
        assertNull(more.preset, "a changed preset is a curve of one's own")
        assertEquals(c.speedAt(1_200_000), more.points[1].speed, 1e-9)
        assertNull(more.withPoint(1_200_100), "no room for a second one there")
        val pushed = more.movePoint(1, 99_000_000, 50.0).points
        assertTrue(pushed[1].atUs < pushed[2].atUs); assertEquals(Limits.MAX_CURVE_SPEED, pushed[1].speed)
        assertEquals(0, more.movePoint(0, 4_000_000, 1.0).points[0].atUs, "the edges move only up and down")
        assertNull(more.withoutPoint(0)); assertEquals(c.points, more.withoutPoint(1)!!.points)
        val full = generateSequence(SpeedCurve.flat(0, 8_000_000, 1.0)) { x -> x.withPoint(x.points[x.points.size - 2].atUs / 2 + 4_000_000) }.take(30).last()
        assertTrue(full.points.size <= Limits.MAX_CURVE_POINTS)
    }

    @Test fun CC_EDIT_05_documentsCarryTheCurveAndRefuseABrokenOne() {
        val p = curved()
        assertEquals(p, ProjectJson.decode(ProjectJson.encode(p)))
        assertFailsWith<IllegalArgumentException> { SpeedCurve(emptyList()) }
        assertFailsWith<IllegalArgumentException> { SpeedCurve(listOf(SpeedPoint(0, 0.0), SpeedPoint(5, 1.0))) }
    }

    @Test fun CC_EDIT_05_anAgentsCurveIsNamedAndMergesWithTheUsersEdits() {
        val before = project()
        val theirs = TimelineOps.setSpeedCurve(before, "c0", SpeedPreset.Hero.curve(0, 8_000_000)).copy(revision = 2)
        val change = ProjectDiff.diff(before, theirs).filterIsInstance<Change.SpeedChanged>().single()
        assertTrue(change.curve)
        val mine = TimelineOps.setVolume(before, "c0", 0.4)
        val merged = ProjectMerge.merge(before, mine, theirs).project
        clip(merged).let { assertEquals(0.4, it.volume); assertEquals(SpeedPreset.Hero, it.speedCurve?.preset) }
    }
}
