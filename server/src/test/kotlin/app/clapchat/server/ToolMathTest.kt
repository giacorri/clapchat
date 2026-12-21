package app.clapchat.server

import kotlin.test.assertNull
import kotlin.random.Random
import kotlin.math.sin
import kotlin.math.PI
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.KeyframeTrack
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.server.tools.TrackSample
import app.clapchat.server.tools.ToolMath
import app.clapchat.shared.model.Word
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToolMathTest {
    @Test fun silencesKeepAirNextToSpeechAndCutWholeEdges() {
        val log = """
            [silencedetect @ 0x1] silence_start: 0
            [silencedetect @ 0x1] silence_end: 0.8 | silence_duration: 0.8
            [silencedetect @ 0x1] silence_start: 2.0
            [silencedetect @ 0x1] silence_end: 2.5 | silence_duration: 0.5
            [silencedetect @ 0x1] silence_start: 4.1
        """.trimIndent()
        val silences = ToolMath.parseSilences(log, 5.0)
        assertEquals(listOf(0.0 to 0.8, 2.0 to 2.5, 4.1 to 5.0), silences)
        val cuts = ToolMath.silenceCuts(silences, 5.0, pad = 0.12)
        assertEquals(3, cuts.size)
        assertEquals(0.0, cuts[0].first)
        assertEquals(0.68, cuts[0].second, 1e-9)
        assertEquals(2.12 to 2.38, cuts[1].first.round() to cuts[1].second.round())
        assertEquals(5.0, cuts[2].second)
        // A pause shorter than both paddings plus the minimum cut stays.
        assertTrue(ToolMath.silenceCuts(listOf(1.0 to 1.3), 5.0).isEmpty())
    }

    @Test fun fillersAreRecognisedPerLanguage() {
        assertTrue(ToolMath.isFiller(" Um,", "en"))
        assertTrue(ToolMath.isFiller("ehm...", "it"))
        assertTrue(ToolMath.isFiller("Em,", "it"))
        assertTrue(!ToolMath.isFiller("em", "en"))
        assertTrue(!ToolMath.isFiller("umbrella", "en"))
        assertEquals(listOf(0.0 to 2.0, 3.0 to 4.0), ToolMath.merge(listOf(1.0 to 2.0, 0.0 to 1.5, 3.0 to 4.0)))
    }

    @Test fun captionsAreShortAndBreakAtPunctuationAndPauses() {
        val words = listOf(
            Word("Hello", 0, 300_000), Word("world.", 300_000, 700_000),
            Word("This", 800_000, 950_000), Word("is", 950_000, 1_100_000), Word("a", 1_100_000, 1_150_000), Word("test", 1_150_000, 1_500_000),
            Word("after", 3_000_000, 3_400_000), Word("pause", 3_400_000, 3_900_000),
        )
        val caps = ToolMath.captions(words)
        assertEquals(listOf("Hello world", "This is a", "test", "after pause"), caps.map { it.text })
        assertEquals(listOf(0L, 300_000L), caps[0].words.map { it.startUs })
        assertEquals(1_150_000, caps[2].startUs)
        // A short last word is held for a moment, but never into the next caption.
        assertEquals(1_650_000, caps[2].endUs)
        assertTrue(caps.zipWithNext().all { (a, b) -> a.endUs <= b.startUs })
    }

    private fun seen(n: Int, at: (Int) -> Double?) = List(n) { i -> at(i).let { TrackSample(it, it != null) } }
    private fun at(keys: List<Keyframe>, us: Long) = TimelineOps.valueAt(listOf(KeyframeTrack(AnimatedProperty.X, keys)), AnimatedProperty.X, us, 0.5)
    /** The fastest the path moves, in frames a second. */
    private fun fastest(keys: List<Keyframe>) = keys.zipWithNext().maxOfOrNull { (a, b) -> abs(b.value - a.value) / ((b.atUs - a.atUs) / 1e6) } ?: 0.0

    @Test fun CC_AI_05_roomIsAlongTheSideThatIsCut() {
        assertEquals("x", ToolMath.room(2880.0, 3840.0, 1080, 1920).axis)
        assertEquals(4.0 / 3, ToolMath.room(2880.0, 3840.0, 1080, 1920).zoom, 1e-9)
        assertEquals("y", ToolMath.room(1080.0, 1920.0, 1080, 1080).axis)
        listOf(576.0 to 1024.0, 480.0 to 854.0, 1080.0 to 1920.0).forEach { (w, h) -> assertNull(ToolMath.room(w, h, 1080, 1920).axis, "$w x $h") }
    }

    @Test fun CC_AI_05_aStillSubjectGivesAStillViewCentredOnItWithinThePicture() {
        val zoom = 4.0 / 3; val limit = (zoom - 1) / 2
        assertEquals(listOf(Keyframe(0, 0.5)), ToolMath.reframe(seen(40) { 0.5 }, 8.0, zoom, 1.0, 5_000_000))
        assertEquals(0.5 - 0.1 * zoom, ToolMath.reframe(seen(40) { 0.6 }, 8.0, zoom, 1.0, 5_000_000).single().value, 1e-6)
        assertEquals(0.5 - limit, ToolMath.reframe(seen(40) { 0.95 }, 8.0, zoom, 1.0, 5_000_000).single().value, 1e-6)
        assertTrue(ToolMath.reframe(emptyList(), 8.0, zoom, 1.0, 5_000_000).isEmpty())
    }

    @Test fun CC_AI_05_smallSwaysAndDetectorJitterMoveNothing() {
        val r = Random(4)
        val keys = ToolMath.reframe(seen(64) { i -> 0.5 + 0.04 * sin(i / 8.0 * 2 * PI / 1.5) + r.nextDouble(-0.015, 0.015) }, 8.0, 4.0 / 3, 1.0, 8_000_000)
        assertTrue(keys.maxOf { it.value } - keys.minOf { it.value } < 0.02, "$keys")
    }

    @Test fun CC_AI_05_aCrossingSubjectIsFollowedSmoothlyAndAJumpNeverJerks() {
        val zoom = 3.16
        val pan = ToolMath.reframe(seen(48) { i -> 0.25 + 0.5 * i / 47 }, 8.0, zoom, 1.0, 6_000_000)
        assertTrue(pan.zipWithNext().all { (a, b) -> b.value <= a.value + 1e-6 }, "one way only: $pan")
        (0..60).forEach { k ->
            val us = k * 100_000L
            val subject = 0.5 + (0.25 + 0.5 * us / 6e6 - 0.5) * zoom + (at(pan, us) - 0.5)
            assertTrue(abs(subject - 0.5) < 0.3, "at $us the subject is at $subject of the frame")
        }
        val jump = ToolMath.reframe(seen(48) { i -> if (i < 24) 0.3 else 0.7 }, 8.0, zoom, 1.0, 6_000_000)
        assertTrue(fastest(jump) <= ToolMath.MAX_PAN + 0.02, "${fastest(jump)} frames a second")
        assertTrue(jump.first().value > 0.9 && jump.last().value < 0.1, "$jump")
        // A sped-up clip is as calm on the timeline as any other.
        val fast = ToolMath.reframe(seen(48) { i -> if (i < 24) 0.3 else 0.7 }, 8.0, zoom, 2.5, 2_400_000)
        assertTrue(fastest(fast) <= ToolMath.MAX_PAN + 0.02, "${fastest(fast)} frames a second")
        assertEquals(2_400_000, fast.last().atUs)
    }

    @Test fun CC_AI_05_theViewWaitsWhereTheSubjectLeft() {
        val left = ToolMath.reframe(seen(48) { i -> if (i < 16) 0.45 - 0.025 * i else null }, 8.0, 4.0 / 3, 1.0, 6_000_000)
        val end = at(left, 3_500_000)
        assertTrue((3_500_000L..6_000_000L step 100_000).all { abs(at(left, it) - end) < 0.02 }, "$left")
    }

    @Test fun missingSamplesAreFilledAndSmoothed() {
        val filled = ToolMath.fill(listOf(null, 0.2, null, 0.6, null))
        assertEquals(listOf(0.2, 0.2, 0.4, 0.6, 0.6), filled.map { it.round() })
        val jumpy = DoubleArray(21) { if (it == 10) 1.0 else 0.0 }
        assertTrue(ToolMath.smooth(jumpy, 2.0)[10] < 0.3)
    }

    private fun Double.round() = Math.round(this * 1000) / 1000.0
}
