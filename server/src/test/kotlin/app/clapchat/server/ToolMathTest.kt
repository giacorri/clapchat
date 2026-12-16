package app.clapchat.server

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

    @Test fun reframeCentresTheSubjectWithinTheFrame() {
        // 1920x1080 in 1080x1920: the picture is 3.16 frame widths wide.
        val r = 1920.0 * (1920.0 / 1080) / 1080
        val still = ToolMath.reframe(List(20) { 0.5 }, 4.0, 1920, 1080, 1080, 1920, 1.0, 4_000_000)
        assertTrue(still.all { abs(it.value - 0.5) < 1e-9 })
        val right = ToolMath.reframe(List(20) { 0.75 }, 4.0, 1920, 1080, 1080, 1920, 1.0, 4_000_000)
        assertEquals(0.5 - 0.25 * r, right.first().value, 1e-9)
        // A subject at the very edge stops at the edge of the picture: no empty border.
        val edge = ToolMath.reframe(List(20) { 1.0 }, 4.0, 1920, 1080, 1080, 1920, 1.0, 4_000_000)
        assertEquals(0.5 - (r - 1) / 2, edge.first().value, 1e-9)
        // At 2x speed, 1 s of clip covers 2 s of source.
        val moving = ToolMath.reframe(List(40) { i -> if (i < 8) 0.3 else 0.7 }, 4.0, 1920, 1080, 1080, 1920, 2.0, 5_000_000)
        assertTrue(moving.first().value > 0.5 && moving.last().value < 0.5)
        assertEquals(5_000_000, moving.last().atUs)
        // A vertical source in a vertical project already fills it.
        assertTrue(ToolMath.reframe(List(4) { 0.2 }, 4.0, 1080, 1920, 1080, 1920, 1.0, 1_000_000).isEmpty())
    }

    @Test fun missingSamplesAreFilledAndSmoothed() {
        val filled = ToolMath.fill(listOf(null, 0.2, null, 0.6, null))
        assertEquals(listOf(0.2, 0.2, 0.4, 0.6, 0.6), filled.map { it.round() })
        val jumpy = DoubleArray(21) { if (it == 10) 1.0 else 0.0 }
        assertTrue(ToolMath.smooth(jumpy, 2.0)[10] < 0.3)
    }

    private fun Double.round() = Math.round(this * 1000) / 1000.0
}
