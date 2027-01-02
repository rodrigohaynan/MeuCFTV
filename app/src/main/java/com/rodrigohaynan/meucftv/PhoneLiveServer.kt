package com.rodrigohaynan.meucftv

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Dados que o Hub publica na nuvem para os outros celulares acharem a câmera ao vivo. */
object HubInfo {
    data class Data(
        val name: String,
        val password: String,
        val addresses: List<HubAddress>,
        /** Pasta das gravações da câmera do Hub na nuvem. */
        val slug: String = "",
        /** Câmeras que mudaram de IP na casa: IP antigo -> IP novo. */
        val moved: Map<String, String> = emptyMap()
    )

    fun toJson(
        name: String,
        password: String,
        addresses: List<HubAddress>,
        slug: String = "",
        moved: Map<String, String> = emptyMap()
    ): String =
        org.json.JSONObject()
            .put("name", name)
            .put("slug", slug)
            .put("port", PhoneLiveServer.PORT)
            .put("path", PhoneLiveServer.PATH)
            .put("user", PhoneLiveServer.USER)
            .put("password", password)
            .put(
                "addresses",
                org.json.JSONArray().apply {
                    addresses.forEach { address ->
                        put(
                            org.json.JSONObject()
                                .put("interface", address.interfaceName)
                                .put("address", address.address)
                                .put("tailscale", address.isTailscale)
                        )
                    }
                }
            )
            .put("moved", org.json.JSONObject(moved))
            .put("updated", System.currentTimeMillis())
            .toString()

    fun parse(text: String): Data? = runCatching {
        val json = org.json.JSONObject(text)
        val array = json.optJSONArray("addresses")
        val addresses = (0 until (array?.length() ?: 0)).mapNotNull { index ->
            val item = array?.optJSONObject(index) ?: return@mapNotNull null
            val address = item.optString("address")
            if (address.isBlank()) null else HubAddress(
                item.optString("interface"),
                address,
                item.optBoolean("tailscale", false)
            )
        }
        Data(
            name = json.optString("name").ifBlank { "Celular" },
            password = json.optString("password"),
            addresses = addresses,
            slug = json.optString("slug").ifBlank { cameraSlug(json.optString("name").ifBlank { "Celular" }) },
            moved = json.optJSONObject("moved")?.let { map ->
                map.keys().asSequence().associateWith { map.optString(it) }
            }.orEmpty()
        )
    }.getOrNull()
}

/**
 * Servidor RTSP mínimo que transmite ao vivo a câmera do celular Hub
 * (H.264 por RTP sobre TCP, porta [PORT], caminho [PATH]).
 * Assim os outros celulares (no Wi‑Fi de casa ou pelo Tailscale) veem a
 * câmera do celular em tempo real, como uma câmera IP.
 */
object PhoneLiveServer {
    const val PORT = 8556
    const val PATH = "/celular"
    const val USER = "admin"

    private const val MAX_PAYLOAD = 1_400
    private const val MAX_CLIENTS = 12

    private val guard = LoginGuard()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var password = ""
    @Volatile private var cameraName = "Celular"

    /** Situação da gravação neste Hub, mandada aos outros celulares no OPTIONS. */
    @Volatile var statusProvider: () -> String = { "" }
    /** Pede ao codificador um quadro completo já: quem acabou de conectar vê a imagem na hora. */
    @Volatile var requestKeyFrame: (() -> Unit)? = null
    @Volatile private var lastKeyRequestAt = 0L
    /** Lanterna do celular-câmera: recebe o comando (ou null) e devolve a situação. */
    @Volatile var lightControl: ((String?) -> PhoneLightState)? = null

    private fun askKeyFrame() {
        val now = System.nanoTime() / 1_000_000L
        if (now - lastKeyRequestAt < 1_000L) return
        lastKeyRequestAt = now
        runCatching { requestKeyFrame?.invoke() }
    }

    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null

    // Áudio do microfone (AAC-LC), quando "Gravar o som do microfone" está ligado.
    @Volatile private var audioConfig: ByteArray? = null
    @Volatile private var audioRate = 16_000
    @Volatile private var audioChannels = 1

    private val clients = CopyOnWriteArrayList<Client>()
    private val ssrc = Random.nextInt()

    val isRunning: Boolean
        get() = server != null

    val viewers: Int
        get() = clients.count { it.playing }

    @Synchronized
    fun start(name: String, livePassword: String) {
        cameraName = name
        password = livePassword
        if (server != null) return

        val socket = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))
            }
        }.getOrNull() ?: return

        server = socket
        Thread({ acceptLoop(socket) }, "MeuCFTV-LiveServer").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        clients.forEach { it.close() }
        clients.clear()
    }

    /** SPS/PPS do codificador (com ou sem código de início). */
    fun setParameterSets(spsNal: ByteArray, ppsNal: ByteArray) {
        sps = stripStartCode(spsNal)
        pps = stripStartCode(ppsNal)
    }

    fun setAudioConfig(config: ByteArray, sampleRate: Int, channels: Int) {
        audioRate = sampleRate
        audioChannels = channels
        audioConfig = config
    }

    fun clearAudio() {
        audioConfig = null
    }

    /** Quadro AAC cru (sem ADTS) do codificador do microfone. */
    fun onAudio(frame: ByteArray, ptsUs: Long) {
        if (clients.isEmpty() || frame.isEmpty() || frame.size > 8_000) return
        val timestamp = ptsUs * audioRate / 1_000_000L
        for (client in clients) {
            if (client.playing) client.offerAudio(frame, timestamp)
        }
    }

    /** Quadro H.264 do codificador (Annex-B). */
    fun onFrame(annexB: ByteArray, ptsUs: Long, key: Boolean) {
        if (clients.isEmpty()) return
        val nals = splitAnnexB(annexB)
        if (nals.isEmpty()) return
        val timestamp = ptsUs * 90L / 1_000L
        // Alguns codificadores não marcam o quadro-chave: confere também pelo conteúdo.
        val isKey = key || nals.any { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 5 }
        for (client in clients) {
            if (client.playing) client.offer(nals, timestamp, isKey)
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val connection = runCatching { socket.accept() }.getOrNull() ?: break
            val peer = connection.inetAddress
            // Só a rede de casa (e o túnel, que chega por 127.0.0.1). Direto da internet, não.
            if (!NetRules.isLocalPeer(peer) || guard.isBlocked(peer.hostAddress.orEmpty()) ||
                clients.size >= MAX_CLIENTS
            ) {
                runCatching { connection.close() }
                continue
            }
            val client = runCatching { Client(connection) }.getOrNull() ?: continue
            clients += client
            Thread({ client.handle() }, "MeuCFTV-LiveClient").apply {
                isDaemon = true
                start()
            }
        }
    }

    private class Client(private val socket: Socket) {
        private val peer = socket.inetAddress?.hostAddress.orEmpty()
        @Volatile var playing = false
        @Volatile private var closed = false

        private val output: OutputStream = socket.getOutputStream()
        private val queue = LinkedBlockingQueue<ByteArray>(600)
        private var waitingKey = true
        private var sequence = Random.nextInt(0, 65_535)
        private var audioSequence = Random.nextInt(0, 65_535)
        private val audioSsrc = Random.nextInt()
        @Volatile private var videoChannel = 0
        @Volatile private var audioChannel = -1
        private val sessionId = Random.nextLong(10_000_000L, 99_999_999L).toString()

        fun handle() {
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                // Quem conecta e não pede o vídeo é desconectado; depois do PLAY não há limite.
                socket.soTimeout = 30_000
                val input = BufferedInputStream(socket.getInputStream())
                Thread({ sendLoop() }, "MeuCFTV-LiveSend").apply {
                    isDaemon = true
                    start()
                }

                while (!closed) {
                    val first = input.read()
                    if (first < 0) break

                    if (first == '$'.code) {
                        // RTCP/RTP do cliente em modo intercalado: ignora.
                        input.read()
                        val high = input.read()
                        val low = input.read()
                        if (low < 0) break
                        skip(input, (high shl 8) or low)
                        continue
                    }

                    val head = readHead(input, first) ?: break
                    handleRequest(head, input)
                }
            } catch (_: Exception) {
                // conexão encerrada
            } finally {
                close()
            }
        }

        private fun handleRequest(head: String, input: InputStream) {
            val lines = head.split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            val method = requestLine.getOrNull(0).orEmpty().uppercase(Locale.US)
            val url = requestLine.getOrNull(1).orEmpty()

            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val index = line.indexOf(':')
                if (index > 0) {
                    headers[line.substring(0, index).trim().lowercase(Locale.US)] =
                        line.substring(index + 1).trim()
                }
            }
            val cseq = headers["cseq"] ?: "0"
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength > 64 * 1024) {
                close()
                return
            }
            if (contentLength > 0) skip(input, contentLength)

            val nameHeader = "X-MeuCFTV-Name: ${cameraName.replace("\r", "").replace("\n", "")}"

            val login = headers["authorization"]
            if (!authorized(login)) {
                // O primeiro pedido vem sempre sem senha; só conta como erro senha errada.
                // (pelo túnel todos chegam por 127.0.0.1: travar um travaria todos).
                if (login != null && socket.inetAddress?.isLoopbackAddress != true) guard.failed(peer)
                reply(
                    cseq,
                    "401 Unauthorized",
                    listOf("WWW-Authenticate: Basic realm=\"MeuCFTV\"", nameHeader)
                )
                return
            }

            if (login != null) guard.succeeded(peer)

            when (method) {
                "OPTIONS" -> reply(
                    cseq,
                    "200 OK",
                    listOf(
                        "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, SET_PARAMETER, TEARDOWN",
                        nameHeader,
                        "${HubStatusProbe.HEADER}: " + HubStatusProbe.encode(
                            runCatching { statusProvider() }.getOrDefault("")
                        )
                    )
                )

                "DESCRIBE" -> {
                    val spsNal = sps
                    val ppsNal = pps
                    if (spsNal == null || ppsNal == null) {
                        reply(cseq, "503 Service Unavailable", emptyList())
                        return
                    }
                    val base = if (url.endsWith("/")) url else "$url/"
                    reply(
                        cseq,
                        "200 OK",
                        listOf("Content-Base: $base", "Content-Type: application/sdp"),
                        sdp(spsNal, ppsNal)
                    )
                }

                "SETUP" -> {
                    val transport = headers["transport"].orEmpty()
                    if (!transport.contains("TCP", ignoreCase = true)) {
                        reply(cseq, "461 Unsupported Transport", emptyList())
                        return
                    }
                    val isAudio = url.contains("trackID=1")
                    val match = Regex("interleaved=(\\d+)-(\\d+)").find(transport)
                    val channel = match?.groupValues?.get(1)?.toIntOrNull() ?: if (isAudio) 2 else 0
                    val interleaved = match?.value ?: "interleaved=$channel-${channel + 1}"
                    if (isAudio) audioChannel = channel else videoChannel = channel
                    reply(
                        cseq,
                        "200 OK",
                        listOf(
                            "Transport: RTP/AVP/TCP;unicast;$interleaved",
                            "Session: $sessionId;timeout=60"
                        )
                    )
                }

                "PLAY" -> {
                    reply(
                        cseq,
                        "200 OK",
                        listOf("Session: $sessionId", "Range: npt=0.000-")
                    )
                    socket.soTimeout = 0
                    waitingKey = true
                    playing = true
                }

                "TEARDOWN" -> {
                    reply(cseq, "200 OK", listOf("Session: $sessionId"))
                    close()
                }

                "GET_PARAMETER", "SET_PARAMETER" -> {
                    // Lanterna: o comando vem no cabeçalho; a resposta traz a situação.
                    val command = headers[PhoneLightState.HEADER.lowercase()]?.trim()
                        ?.takeIf { method == "SET_PARAMETER" }
                    val light = runCatching { lightControl?.invoke(command) }.getOrNull() ?: PhoneLightState()
                    reply(
                        cseq,
                        "200 OK",
                        listOf("Session: $sessionId", "${PhoneLightState.HEADER}: ${light.encode()}")
                    )
                }

                else -> reply(cseq, "200 OK", listOf("Session: $sessionId"))
            }
        }

        private fun authorized(header: String?): Boolean {
            val expected = password
            if (expected.isBlank()) return true
            if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return false
            val decoded = runCatching {
                String(Base64.decode(header.substring(6).trim(), Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull() ?: return false
            return java.security.MessageDigest.isEqual(
                decoded.substringAfter(':').toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8)
            )
        }

        private fun reply(cseq: String, status: String, headers: List<String>, body: String? = null) {
            val text = StringBuilder()
                .append("RTSP/1.0 ").append(status).append("\r\n")
                .append("CSeq: ").append(cseq).append("\r\n")
                .append("Server: MeuCFTV\r\n")
            headers.forEach { text.append(it).append("\r\n") }
            val bodyBytes = body?.toByteArray(Charsets.UTF_8)
            if (bodyBytes != null) {
                text.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            text.append("\r\n")

            synchronized(output) {
                output.write(text.toString().toByteArray(Charsets.UTF_8))
                if (bodyBytes != null) output.write(bodyBytes)
                output.flush()
            }
        }

        fun offer(nals: List<ByteArray>, timestamp: Long, key: Boolean) {
            if (closed) return
            if (waitingKey && !key) {
                askKeyFrame()
                return
            }

            val frame = ArrayList<ByteArray>(nals.size + 2)
            if (key) {
                waitingKey = false
                sps?.let { frame += it }
                pps?.let { frame += it }
            }
            frame += nals

            val packets = ArrayList<ByteArray>()
            frame.forEachIndexed { index, nal ->
                packetize(nal, index == frame.lastIndex, timestamp, packets)
            }


            if (queue.remainingCapacity() < packets.size) {
                // Rede lenta: descarta e espera o próximo quadro-chave.
                queue.clear()
                waitingKey = true
                return
            }
            packets.forEach { queue.offer(it) }
        }

        /** AAC em RTP (RFC 3640, AAC-hbr): 1 quadro por pacote. */
        fun offerAudio(frame: ByteArray, timestamp: Long) {
            val channel = audioChannel
            if (closed || channel < 0 || waitingKey) return
            val payload = ByteArray(4 + frame.size)
            payload[0] = 0
            payload[1] = 16 // 16 bits de AU-header
            payload[2] = (frame.size shr 5).toByte()
            payload[3] = ((frame.size and 0x1F) shl 3).toByte()
            System.arraycopy(frame, 0, payload, 4, frame.size)
            val seq = audioSequence
            audioSequence = (audioSequence + 1) and 0xFFFF
            val packet = rawRtp(payload, channel, 97, true, timestamp, seq, audioSsrc)
            if (queue.remainingCapacity() > 0) queue.offer(packet)
        }

        private fun packetize(nal: ByteArray, lastOfFrame: Boolean, timestamp: Long, out: MutableList<ByteArray>) {
            if (nal.isEmpty()) return
            if (nal.size <= MAX_PAYLOAD) {
                out += rtp(nal, 0, nal.size, null, lastOfFrame, timestamp)
                return
            }

            val header = nal[0].toInt() and 0xFF
            val indicator = (header and 0xE0) or 28
            val type = header and 0x1F
            var position = 1
            while (position < nal.size) {
                val size = minOf(MAX_PAYLOAD - 2, nal.size - position)
                val start = position == 1
                val end = position + size >= nal.size
                val fuHeader = type or (if (start) 0x80 else 0) or (if (end) 0x40 else 0)
                out += rtp(
                    nal,
                    position,
                    size,
                    byteArrayOf(indicator.toByte(), fuHeader.toByte()),
                    lastOfFrame && end,
                    timestamp
                )
                position += size
            }
        }

        private fun rtp(
            data: ByteArray,
            offset: Int,
            length: Int,
            prefix: ByteArray?,
            marker: Boolean,
            timestamp: Long
        ): ByteArray {
            val prefixSize = prefix?.size ?: 0
            val payload = ByteArray(prefixSize + length)
            if (prefix != null) System.arraycopy(prefix, 0, payload, 0, prefixSize)
            System.arraycopy(data, offset, payload, prefixSize, length)
            val seq = sequence
            sequence = (sequence + 1) and 0xFFFF
            return rawRtp(payload, videoChannel, 96, marker, timestamp, seq, ssrc)
        }

        private fun rawRtp(
            payload: ByteArray,
            channel: Int,
            payloadType: Int,
            marker: Boolean,
            timestamp: Long,
            seq: Int,
            source: Int
        ): ByteArray {
            val rtpSize = 12 + payload.size
            val packet = ByteArray(4 + rtpSize)
            packet[0] = '$'.code.toByte()
            packet[1] = channel.toByte()
            packet[2] = (rtpSize shr 8).toByte()
            packet[3] = (rtpSize and 0xFF).toByte()
            packet[4] = 0x80.toByte()
            packet[5] = ((if (marker) 0x80 else 0) or payloadType).toByte()
            packet[6] = (seq shr 8).toByte()
            packet[7] = (seq and 0xFF).toByte()
            packet[8] = (timestamp shr 24).toByte()
            packet[9] = (timestamp shr 16).toByte()
            packet[10] = (timestamp shr 8).toByte()
            packet[11] = timestamp.toByte()
            packet[12] = (source shr 24).toByte()
            packet[13] = (source shr 16).toByte()
            packet[14] = (source shr 8).toByte()
            packet[15] = source.toByte()
            System.arraycopy(payload, 0, packet, 16, payload.size)
            return packet
        }

        private fun sendLoop() {
            try {
                while (!closed) {
                    val packet = queue.poll(1, TimeUnit.SECONDS) ?: continue
                    synchronized(output) {
                        output.write(packet)
                        if (queue.isEmpty()) output.flush()
                    }
                }
            } catch (_: Exception) {
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            playing = false
            runCatching { socket.close() }
            clients.remove(this)
        }
    }

    private fun sdp(spsNal: ByteArray, ppsNal: ByteArray): String {
        val profile = if (spsNal.size >= 4) {
            String.format(
                Locale.US,
                "%02X%02X%02X",
                spsNal[1].toInt() and 0xFF,
                spsNal[2].toInt() and 0xFF,
                spsNal[3].toInt() and 0xFF
            )
        } else {
            "42E01F"
        }
        val spsB64 = Base64.encodeToString(spsNal, Base64.NO_WRAP)
        val ppsB64 = Base64.encodeToString(ppsNal, Base64.NO_WRAP)
        return "v=0\r\n" +
            "o=- 0 0 IN IP4 0.0.0.0\r\n" +
            "s=MeuCFTV ${cameraName.replace("\r", "").replace("\n", "")}\r\n" +
            "c=IN IP4 0.0.0.0\r\n" +
            "t=0 0\r\n" +
            "a=control:*\r\n" +
            "m=video 0 RTP/AVP 96\r\n" +
            "a=rtpmap:96 H264/90000\r\n" +
            "a=fmtp:96 packetization-mode=1;profile-level-id=$profile;" +
            "sprop-parameter-sets=$spsB64,$ppsB64\r\n" +
            "a=control:trackID=0\r\n" +
            audioSdp()
    }

    private fun audioSdp(): String {
        val config = audioConfig ?: return ""
        val hex = config.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
        return "m=audio 0 RTP/AVP 97\r\n" +
            "a=rtpmap:97 mpeg4-generic/$audioRate/$audioChannels\r\n" +
            "a=fmtp:97 streamtype=5;profile-level-id=15;mode=AAC-hbr;config=$hex;" +
            "sizelength=13;indexlength=3;indexdeltalength=3\r\n" +
            "a=control:trackID=1\r\n"
    }

    private fun readHead(input: InputStream, first: Int): String? {
        val buffer = ByteArrayOutputStream(512)
        buffer.write(first)
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (buffer.size() < 16_384) {
            val value = input.read()
            if (value < 0) return null
            buffer.write(value)
            matched = if (value.toByte() == terminator[matched]) {
                matched + 1
            } else if (value == 13) {
                1
            } else {
                0
            }
            if (matched == 4) {
                return String(buffer.toByteArray(), Charsets.UTF_8).trimEnd()
            }
        }
        return null
    }

    private fun skip(input: InputStream, count: Int) {
        var remaining = count
        while (remaining > 0) {
            if (input.read() < 0) return
            remaining--
        }
    }

    private fun stripStartCode(nal: ByteArray): ByteArray = when {
        nal.size > 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
            nal[2].toInt() == 0 && nal[3].toInt() == 1 -> nal.copyOfRange(4, nal.size)
        nal.size > 3 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
            nal[2].toInt() == 1 -> nal.copyOfRange(3, nal.size)
        else -> nal
    }

    /** Divide Annex-B em NALs (sem código de início). */
    internal fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<IntArray>()
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                (data[i + 2].toInt() == 1 ||
                    (i + 4 <= data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1))
            ) {
                val codeLength = if (data[i + 2].toInt() == 1) 3 else 4
                starts += intArrayOf(i, codeLength)
                i += codeLength
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return if (data.isEmpty()) emptyList() else listOf(data)

        val nals = ArrayList<ByteArray>(starts.size)
        for (index in starts.indices) {
            val begin = starts[index][0] + starts[index][1]
            val end = if (index + 1 < starts.size) starts[index + 1][0] else data.size
            if (end > begin) nals += data.copyOfRange(begin, end)
        }
        return nals
    }
}
