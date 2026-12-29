package com.rodrigohaynan.meucftv

import java.net.Inet6Address
import java.net.InetAddress

/** Regras de quem pode falar com o Hub e do que o túnel remoto pode abrir. */
internal object NetRules {

    /** IPv4 de rede local (casa, Tailscale ou o próprio celular). */
    fun isPrivate(host: String): Boolean {
        val parts = host.split('.').map { it.toIntOrNull() ?: -1 }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 ||
            parts[0] == 127 ||
            (parts[0] == 192 && parts[1] == 168) ||
            (parts[0] == 172 && parts[1] in 16..31) ||
            (parts[0] == 100 && parts[1] in 64..127)
    }

    /** Recusa conexões vindas direto da internet (ex.: IPv6 público do celular). */
    fun isLocalPeer(address: InetAddress?): Boolean {
        if (address == null) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
        if (address is Inet6Address) {
            return (address.address[0].toInt() and 0xFE) == 0xFC // rede local IPv6 (ULA)
        }
        return isPrivate(address.hostAddress.orEmpty())
    }

    /** Portas de administração e arquivos: nunca pelo túnel, a não ser que seja uma câmera cadastrada. */
    private val BLOCKED_PORTS = setOf(
        21, 22, 23, 25, 53, 110, 111, 135, 139, 143, 389, 445, 548, 631, 873, 1433, 1521, 2049, 2375,
        3306, 3389, 5037, 5432, 5555, 5900, 5901, 6379, 9100, 27017
    )

    fun tunnelAllowed(host: String, port: Int, cameras: Set<Pair<String, Int>>, livePort: Int): Boolean {
        if (port !in 1..65535) return false
        if ((host to port) in cameras) return true
        if (!isPrivate(host)) return false
        // No próprio Hub, só a câmera ao vivo.
        if (host.startsWith("127.")) return port == livePort
        return port !in BLOCKED_PORTS
    }
}

/** Trava quem erra a senha muitas vezes (a senha ao vivo é curta). */
internal class LoginGuard(
    private val maxFailures: Int = 8,
    private val blockMs: Long = 60_000L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private class Entry(var failures: Int, var since: Long)

    private val entries = HashMap<String, Entry>()

    @Synchronized
    fun isBlocked(peer: String): Boolean {
        val entry = entries[peer] ?: return false
        if (now() - entry.since > blockMs) {
            entries.remove(peer)
            return false
        }
        return entry.failures >= maxFailures
    }

    @Synchronized
    fun failed(peer: String) {
        if (entries.size > 500) entries.clear()
        val entry = entries.getOrPut(peer) { Entry(0, now()) }
        entry.failures++
        entry.since = now()
    }

    @Synchronized
    fun succeeded(peer: String) {
        entries.remove(peer)
    }
}
