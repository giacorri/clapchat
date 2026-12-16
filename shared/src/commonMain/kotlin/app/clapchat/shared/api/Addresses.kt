package app.clapchat.shared.api

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Where the phone is reaching its server from: the home network, from outside (VPN or public URL), or not at all. */
enum class Reach { Home, Remote, Offline }

/**
 * Picks the address of a server that answers, among the several a pairing carries. Shared so the app
 * and its tests agree on the rules: the address that worked last time is tried first, then home ones,
 * then the rest; every probe runs at once and the most preferred one that answers wins.
 */
object Addresses {
    /** How long one probe may take; a home address answers in milliseconds, a VPN in a few hundred. */
    const val PROBE_TIMEOUT_MS = 2_500L

    fun reachOf(url: String): Reach {
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
        return if (isHomeHost(host)) Reach.Home else Reach.Remote
    }

    /** Private IPv4 ranges and local names; a VPN's 100.64/10 range counts as remote. */
    fun isHomeHost(host: String): Boolean {
        if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || host == "localhost") return true
        val parts = host.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        return parts[0] == 10 || parts[0] == 127 || (parts[0] == 192 && parts[1] == 168) || (parts[0] == 172 && parts[1] in 16..31)
    }

    fun ordered(urls: List<String>, lastGood: String?): List<String> {
        val distinct = urls.distinct()
        val home = distinct.filter { reachOf(it) == Reach.Home }
        val rest = distinct.filterNot { it in home }
        return (listOfNotNull(lastGood?.takeIf { it in distinct }) + home + rest).distinct()
    }

    /**
     * Probes every address at once and returns the preferred one that answered, or null. It returns as
     * soon as every address preferred over an answering one has failed, so a fast home address is not
     * kept waiting for a slow VPN, and a dead home address costs at most [timeoutMs].
     */
    suspend fun pick(urls: List<String>, lastGood: String?, timeoutMs: Long = PROBE_TIMEOUT_MS, probe: suspend (String) -> Boolean): String? = coroutineScope {
        val order = ordered(urls, lastGood)
        if (order.isEmpty()) return@coroutineScope null
        val results = Channel<Pair<Int, Boolean>>(order.size)
        val jobs = order.mapIndexed { i, url ->
            async { results.send(i to (withTimeoutOrNull(timeoutMs) { runCatching { probe(url) }.getOrDefault(false) } ?: false)) }
        }
        val state = arrayOfNulls<Boolean>(order.size)
        var answer: String? = null
        var received = 0
        while (received < order.size) {
            val (i, ok) = results.receive()
            received++
            state[i] = ok
            val first = state.indexOfFirst { it != false }
            if (first < 0) break
            if (state[first] == true) { answer = order[first]; break }
        }
        jobs.forEach { it.cancel() }
        answer
    }
}
