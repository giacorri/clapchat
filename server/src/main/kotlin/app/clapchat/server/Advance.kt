package app.clapchat.server

import java.util.concurrent.ConcurrentHashMap

/**
 * Tells work that takes long from work that is stuck. A job has no longest time: it is given up only when nothing of it has
 * moved for [stallMs]. What moves is a number it reports ([report]) or, for a [process] that is silent while it works, the
 * processor time it uses. A process that did report and then only burns processor time is given [BUSY] times as long.
 */
class Advance(private val stallMs: Long, private val process: ProcessHandle? = null, private val now: () -> Long = System::currentTimeMillis) {
    private val values = ConcurrentHashMap<String, String>()
    @Volatile private var reportedAt = now()
    @Volatile private var reported = false
    private var workedAt = reportedAt
    private var lookedAt = 0L
    private var cpuAtMark = 0L

    /** Only a value that changed counts: ffmpeg repeats its report twice a second even when it is stuck. */
    fun report(key: String, value: String) {
        if (values.put(key, value) != value) { reportedAt = now(); reported = true }
    }

    /** ffmpeg's `-progress` lines and the Python helper's; any other line is only talk. */
    fun line(text: String) {
        when {
            text.startsWith("PROGRESS ") -> report("PROGRESS", text)
            FFMPEG.any { text.startsWith(it) } -> report(text.substringBefore('='), text)
        }
    }

    /** Call it from time to time: it compares with what it saw before. */
    fun stalled(): Boolean {
        val t = now()
        val quiet = t - reportedAt
        if (quiet <= stallMs / 4) return false
        if (process != null && t - lookedAt >= stallMs / 10) {
            lookedAt = t
            val cpu = cpuMs(process)
            // Children come and go, so the sum can also drop.
            if (cpu < cpuAtMark || cpu - cpuAtMark >= WORKING_MS) { workedAt = t; cpuAtMark = cpu }
        }
        return quiet > stallMs && (t - workedAt > stallMs || (reported && quiet > stallMs * BUSY))
    }

    private fun cpuMs(p: ProcessHandle): Long {
        val all = listOf(p) + p.descendants().toList()
        val known = all.map { it.info().totalCpuDuration().orElse(null) ?: return psCpuMs(all) }
        return known.sumOf { it.toMillis() }
    }

    /** On a Mac, Java does not tell the processor time of other processes. */
    private fun psCpuMs(all: List<ProcessHandle>): Long = runCatching {
        val ps = ProcessBuilder("/bin/ps", "-o", "time=", "-p", all.joinToString(",") { it.pid().toString() }).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        ps.inputStream.bufferedReader().readLines().sumOf(::psTime)
    }.getOrDefault(0)

    companion object {
        private val FFMPEG = listOf("frame=", "out_time_us=", "total_size=")
        /** Less than this over the whole wait is a process waking up only to find nothing to do. */
        private const val WORKING_MS = 100L
        private const val BUSY = 6

        /** `ps`'s `1-02:03:04` or `3:04.56` in milliseconds. */
        internal fun psTime(text: String): Long {
            val (days, clock) = text.trim().split('-').let { if (it.size == 2) it[0].toLong() to it[1] else 0L to it[0] }
            return ((days * 86_400 + clock.split(':').fold(0.0) { sum, part -> sum * 60 + part.toDouble() }) * 1000).toLong()
        }

        fun minutes(ms: Long): String = (ms / 60_000).let { if (it == 1L) "a minute" else if (it < 1) "${ms / 1000} seconds" else "$it minutes" }
    }
}
