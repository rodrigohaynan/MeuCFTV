package com.rodrigohaynan.meucftv

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class DiscoveredCamera(
    val host: String,
    val onvifPort: Int?,
    val rtspOpen: Boolean,
    val name: String,
    val hardware: String,
    /** Celular Hub transmitindo a própria câmera (porta 8556). */
    val isPhone: Boolean = false,
    /** Identidade ONVIF (não muda quando o IP muda). */
    val deviceId: String = ""
) {
    val title: String
        get() = name.ifBlank { hardware.ifBlank { "Câmera" } }
}

/**
 * Procura câmeras na rede Wi‑Fi:
 * 1) ONVIF WS-Discovery (multicast 239.255.255.250:3702), que as Yoosee respondem;
 * 2) varredura da porta RTSP 554 na sub-rede /24 do celular.
 */
object CameraDiscovery {

    fun scan(context: Context, onProgress: (String) -> Unit = {}): List<DiscoveredCamera> {
        val found = ConcurrentHashMap<String, DiscoveredCamera>()

        onProgress("Procurando câmeras ONVIF...")
        runCatching { onvifProbe(context) }
            .getOrDefault(emptyList())
            .forEach { found[it.host] = it }

        val subnet = localSubnet()
        if (subnet != null) {
            onProgress("Verificando a rede $subnet.0/24...")
            val ownAddresses = HubNetworkInfo.addresses().map { it.address }.toSet()
            val rtspHosts = scanPort(subnet, 554, ownAddresses)
            for (host in rtspHosts) {
                val existing = found[host]
                found[host] = existing?.copy(rtspOpen = true)
                    ?: DiscoveredCamera(
                        host = host,
                        onvifPort = if (isOpen(host, 5000, 400)) 5000 else null,
                        rtspOpen = true,
                        name = "",
                        hardware = ""
                    )
            }
        }

        // Celulares Hub transmitindo a própria câmera.
        if (subnet != null) {
            onProgress("Procurando celulares Hub com câmera...")
            val ownAddresses = HubNetworkInfo.addresses().map { it.address }.toSet()
            for (host in scanPort(subnet, PhoneLiveServer.PORT, ownAddresses)) {
                val name = phoneCameraName(host)
                found["$host:${PhoneLiveServer.PORT}"] = DiscoveredCamera(
                    host = host,
                    onvifPort = null,
                    rtspOpen = true,
                    name = name,
                    hardware = "Celular Hub",
                    isPhone = true
                )
            }
        }

        // Câmeras achadas só pelo ONVIF: confirma a porta RTSP.
        for ((key, camera) in found) {
            if (!camera.rtspOpen && isOpen(camera.host, 554, 600)) {
                found[key] = camera.copy(rtspOpen = true)
            }
        }

        return found.values.sortedBy { ipSortKey(it.host) }
    }

    /** Lê o nome da câmera do celular Hub no OPTIONS do servidor RTSP. */
    private fun phoneCameraName(host: String): String =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, PhoneLiveServer.PORT), 1_000)
                socket.soTimeout = 1_500
                socket.getOutputStream().write(
                    "OPTIONS rtsp://$host:${PhoneLiveServer.PORT}${PhoneLiveServer.PATH} RTSP/1.0\r\nCSeq: 1\r\n\r\n"
                        .toByteArray(Charsets.UTF_8)
                )
                val text = socket.getInputStream().bufferedReader().let { reader ->
                    val lines = ArrayList<String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        lines += line
                    }
                    lines
                }
                text.firstOrNull { it.startsWith("X-MeuCFTV-Name:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                    .orEmpty()
            }
        }.getOrDefault("").ifBlank { "Celular" }

    internal fun onvifProbe(context: Context): List<DiscoveredCamera> {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("MeuCFTV-ONVIF")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        val results = LinkedHashMap<String, DiscoveredCamera>()
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(0))
                socket.soTimeout = 500

                val target = InetAddress.getByName("239.255.255.250")
                val messages = listOf(
                    probeMessage(withType = true),
                    probeMessage(withType = false)
                )
                repeat(2) {
                    messages.forEach { message ->
                        val bytes = message.toByteArray(Charsets.UTF_8)
                        socket.send(DatagramPacket(bytes, bytes.size, target, 3702))
                    }
                }

                val buffer = ByteArray(65_535)
                val deadline = System.currentTimeMillis() + 3_500L
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    val received = try {
                        socket.receive(packet)
                        true
                    } catch (_: SocketTimeoutException) {
                        false
                    }
                    val sender = packet.address?.hostAddress
                    if (received && sender != null) {
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val camera = parseProbeMatch(text, sender)
                        if (camera != null) results[camera.host] = camera
                    }
                }
            }
        } finally {
            runCatching { lock?.release() }
        }
        return results.values.toList()
    }

    private fun probeMessage(withType: Boolean): String {
        val types = if (withType) "<d:Types>dn:NetworkVideoTransmitter</d:Types>" else ""
        return """<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<e:Header><w:MessageID>uuid:${UUID.randomUUID()}</w:MessageID><w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
<e:Body><d:Probe>$types</d:Probe></e:Body></e:Envelope>"""
    }

    /** Lê XAddrs e Scopes de uma resposta ProbeMatches. */
    internal fun parseProbeMatch(xml: String, sender: String): DiscoveredCamera? {
        if (!xml.contains("ProbeMatch")) return null

        val xaddrs = Regex("<[^>]*XAddrs[^>]*>([^<]*)<").find(xml)?.groupValues?.get(1).orEmpty()
        val scopes = Regex("<[^>]*Scopes[^>]*>([^<]*)<").find(xml)?.groupValues?.get(1).orEmpty()

        var host = sender
        var port: Int? = null
        for (address in xaddrs.trim().split(Regex("\\s+")).filter { it.isNotBlank() }) {
            val uri = runCatching { URI(address) }.getOrNull() ?: continue
            val uriHost = uri.host ?: continue
            if (uriHost.contains(':')) continue // ignora IPv6
            host = uriHost
            port = if (uri.port > 0) uri.port else 80
            break
        }

        fun scope(kind: String): String =
            scopes.split(Regex("\\s+"))
                .firstOrNull { it.contains("onvif.org/$kind/", ignoreCase = true) }
                ?.substringAfter("/$kind/")
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                ?.trim()
                .orEmpty()

        return DiscoveredCamera(
            host = host,
            onvifPort = port,
            rtspOpen = false,
            name = scope("name"),
            hardware = scope("hardware"),
            deviceId = Regex("EndpointReference[^>]*>\\s*<[^>]*Address[^>]*>\\s*([^<\\s]+)")
                .find(xml)?.groupValues?.get(1)?.substringAfterLast("uuid:").orEmpty()
        )
    }

    /** Ex.: "192.168.0" (sub-rede /24 do Wi‑Fi). */
    private fun localSubnet(): String? {
        val interfaces = runCatching {
            Collections.list(NetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())

        val candidates = interfaces
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }

        for (network in candidates) {
            if (network.name.contains("tun") || network.name.contains("tailscale")) continue
            for (address in Collections.list(network.inetAddresses)) {
                if (address !is Inet4Address || address.isLoopbackAddress) continue
                if (!address.isSiteLocalAddress) continue
                val host = address.hostAddress ?: continue
                if (HubNetworkInfo.isMobileData(network.name, host)) continue // nunca varre a rede do 4G
                return host.substringBeforeLast('.')
            }
        }
        return null
    }

    private fun scanPort(subnet: String, port: Int, skip: Set<String>): List<String> {
        val open = Collections.synchronizedList(ArrayList<String>())
        val pool = Executors.newFixedThreadPool(48)
        for (last in 1..254) {
            val host = "$subnet.$last"
            if (host in skip) continue
            pool.execute {
                if (isOpen(host, port, 450)) open += host
            }
        }
        pool.shutdown()
        pool.awaitTermination(20, TimeUnit.SECONDS)
        pool.shutdownNow()
        return open.toList()
    }

    internal fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)

    private fun ipSortKey(host: String): Long =
        host.split('.').fold(0L) { acc, part -> acc * 256 + (part.toLongOrNull() ?: 0L) }
}
