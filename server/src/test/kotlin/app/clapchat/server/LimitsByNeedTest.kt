package app.clapchat.server

import app.clapchat.server.tools.Proc
import app.clapchat.server.tools.ToolCosts
import app.clapchat.server.tools.ToolException
import app.clapchat.server.tools.ToolStep
import app.clapchat.server.tools.ToolsConfig
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What replaced the fixed caps: time that counts only while nothing moves, and space measured on the disk. */
class LimitsByNeedTest {
    private val dir: Path = Files.createTempDirectory("clapchat-limits")

    @AfterTest fun cleanUp() { dir.toFile().deleteRecursively() }

    @Test fun workThatMovesIsNeverStoppedHoweverLongItTakes() {
        var now = 0L
        val a = Advance(600_000, now = { now })
        repeat(1_000) { now += 500_000; a.line("frame=$it"); assertFalse(a.stalled(), "after ${now / 3_600_000} hours") }
        // The same report again and again is not progress.
        repeat(3) { now += 250_000; a.line("frame=999"); a.line("speed=1x") }
        assertTrue(a.stalled())
    }

    @Test fun theProcessorTimeReadsAsPsWritesIt() {
        assertEquals(184_560, Advance.psTime("  3:04.56"))
        assertEquals(93_784_000, Advance.psTime("1-02:03:04"))
    }

    @Test fun aToolRunsPastTheWaitGivenToAStuckOne() = runBlocking {
        val proc = Proc(ToolsConfig(stallSeconds = 2))
        proc.run(listOf("sh", "-c", "for i in 1 2 3 4 5 6 7 8; do echo out_time_us=\$i; sleep 0.6; done"))
        // Silent but working counts as moving too: some steps have nothing to report. One process does the work: the time
        // of children that already ended is counted nowhere.
        proc.run(listOf("sh", "-c", "while :; do :; done & busy=\$!; sleep 5; kill \$busy"))
        val started = System.currentTimeMillis()
        val e = assertFailsWith<ToolException> { proc.run(listOf("sleep", "60")) }
        assertTrue(System.currentTimeMillis() - started < 10_000)
        assertContains(e.message.orEmpty(), "nothing had moved")
        assertContains(assertFailsWith<ToolException> { proc.run(listOf("sh", "-c", "echo 'write: No space left on device' >&2; exit 1")) }.message.orEmpty(), "disk filled up")
    }

    @Test fun theDiskDecidesWhatFitsAndTheMessageSaysHowMuchToFree() {
        var free = 100_000_000_000L
        val costs = ToolCosts(dir.resolve("costs.json"), dir, dir, 2_000_000_000) { free }
        // Ten minutes of a 3840×2880 camera at 48 frames a second.
        val steps = listOf(ToolStep(ToolCosts.REVERSE, 3840 * 2880 / 1e6 * 600 * 48, copies = 1))
        val fits = costs.estimate(steps)
        assertEquals(null, fits.problem)
        assertTrue(fits.seconds > 600)
        free = 20_000_000_000
        assertContains(assertNotNull(costs.estimate(steps).problem), "Free ${ToolCosts.gigabytes(fits.bytes - 18_000_000_000)} more")
        assertEquals(413, assertFailsWith<ApiFailure> { costs.check(steps) }.status)
    }

    @Test fun theGuessFollowsWhatJobsReallyTook() {
        val file = dir.resolve("costs.json")
        fun costs() = ToolCosts(file, dir, dir, 0) { Long.MAX_VALUE }
        val step = listOf(ToolStep(ToolCosts.SLOW_RIFE, 1_000.0))
        val c = costs()
        repeat(12) { c.learn(step, 400.0, 5_000_000) }
        val later = costs().estimate(step)
        assertTrue(later.seconds in 395..405, "remembered across restarts: $later")
        assertTrue(later.bytes in 4_900_000..5_300_000, "$later")
    }

    @Test fun freeMemoryOnAMacCountsWhatItGivesBackAtOnce() {
        val text = """
            Mach Virtual Memory Statistics: (page size of 16384 bytes)
            Pages free:                               10000.
            Pages active:                            300000.
            Pages inactive:                          200000.
            Pages speculative:                         5000.
            File-backed pages:                       150000.
        """.trimIndent()
        assertEquals(16384L * (10_000 + 5_000 + 150_000), Machine.fromVmStat(text))
        assertTrue(Machine.availableMemory() > 0)
    }
}
