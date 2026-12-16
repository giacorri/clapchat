package app.clapchat.server

import app.clapchat.shared.api.Addresses as Rules
import java.net.Inet4Address
import java.net.NetworkInterface

/** The addresses the pairing code carries: the configured ones, then (when enabled) detected ones. */
object ServerAddresses {
    fun all(config: Config, detected: () -> List<String> = { detect(config.port) }): List<String> =
        (config.publicUrls + if (config.detectAddresses) detected() else emptyList()).distinct()

    /** Private (home) and 100.64/10 (VPN such as Tailscale) IPv4 addresses of this machine's interfaces. */
    fun detect(port: Int): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.name.startsWith("docker") && !it.name.startsWith("br-") && !it.name.startsWith("veth") }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress }
            .filter { Rules.isHomeHost(it) || isVpn(it) }
            .sortedBy { if (Rules.isHomeHost(it)) 0 else 1 }
            .map { "http://$it:$port" }
    }.getOrDefault(emptyList())

    /** The carrier-grade NAT range Tailscale and similar VPNs use. */
    fun isVpn(ip: String): Boolean {
        val p = ip.split('.').mapNotNull { it.toIntOrNull() }
        return p.size == 4 && p[0] == 100 && p[1] in 64..127
    }
}
