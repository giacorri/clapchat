package app.clapchat.server

import java.io.File
import java.util.concurrent.TimeUnit

/** What this machine has free now. */
object Machine {
    const val DISK_FULL = "The server's disk filled up. Free some space on it and try again."

    /** How the system and FFmpeg both say it. */
    fun saysDiskFull(text: String?): Boolean = text != null && "No space left on device" in text

    /** Bytes of memory programs can still take without pushing others out, within the container's limit if there is one. */
    fun availableMemory(): Long = listOfNotNull(linux(), cgroup(), mac()).minOrNull()
        // Neither Linux nor macOS: assume a modest machine rather than an unlimited one.
        ?: (4L shl 30)

    private fun linux(): Long? = runCatching {
        File("/proc/meminfo").readLines().first { it.startsWith("MemAvailable:") }.split(Regex("\\s+"))[1].toLong() * 1024
    }.getOrNull()

    private fun cgroup(): Long? = runCatching {
        File("/sys/fs/cgroup/memory.max").readText().trim().toLong() - File("/sys/fs/cgroup/memory.current").readText().trim().toLong()
    }.getOrNull()

    private fun mac(): Long? = if (!System.getProperty("os.name").startsWith("Mac")) null else runCatching {
        val p = ProcessBuilder("/usr/bin/vm_stat").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(5, TimeUnit.SECONDS)
        fromVmStat(text)
    }.getOrNull()

    /** Free pages, and those of files read before, which macOS gives back at once. */
    internal fun fromVmStat(text: String): Long? {
        val page = Regex("page size of (\\d+) bytes").find(text)?.groupValues?.get(1)?.toLong() ?: return null
        fun pages(name: String) = Regex("$name:\\s+(\\d+)").find(text)?.groupValues?.get(1)?.toLong()
        val free = pages("Pages free") ?: return null
        return page * (free + (pages("Pages speculative") ?: 0) + minOf(pages("Pages inactive") ?: 0, pages("File-backed pages") ?: 0))
    }
}
