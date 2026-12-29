package com.rodrigohaynan.meucftv

import android.content.Context
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

/*
 * Acesso remoto (fora de casa) sem Tailscale.
 *
 * O celular que assiste e o celular Hub abrem uma conexão WebRTC direta pela
 * internet (como chamada de vídeo). O "convite" e a "resposta" passam por um
 * arquivinho na nuvem do próprio usuário (R2 ou Drive), sem servidor nosso.
 *
 * Por essa conexão passam túneis TCP: o player conecta em 127.0.0.1:<porta> neste
 * celular e o Hub repassa para a câmera na rede de casa (ex.: 192.168.15.5:554).
 * Assim o mesmo player RTSP funciona em casa e fora, com vídeo e som.
 */

/** Peças WebRTC usadas pelos dois lados (só canais de dados). */
internal object Rtc {
    const val OFFER_FILE = "_rtc_offer.json"
    const val ANSWER_FILE = "_rtc_answer.json"
    /** O Hub escreve aqui a cada minuto: prova de que está vivo e nesta nuvem. */
    const val ALIVE_FILE = "_hub_alive.json"

    fun cloudLabel(cloud: CloudConfig): String =
        if (cloud.isDrive) "Google Drive ${cloud.driveEmail}".trim() else "Cloudflare R2 (${cloud.bucket})"

    fun clock(millis: Long): String =
        java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("pt", "BR")).format(java.util.Date(millis))

    @Volatile private var factory: PeerConnectionFactory? = null

    @Synchronized
    fun factory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        val created = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()
        factory = created
        return created
    }

    fun config(): PeerConnection.RTCConfiguration =
        PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
            )
        ).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

    fun createSdp(peer: PeerConnection, offer: Boolean): SessionDescription {
        val latch = CountDownLatch(1)
        var result: SessionDescription? = null
        var error: String? = null
        val observer = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                result = sdp
                latch.countDown()
            }

            override fun onSetSuccess() = Unit

            override fun onCreateFailure(message: String?) {
                error = message
                latch.countDown()
            }

            override fun onSetFailure(message: String?) = Unit
        }
        if (offer) peer.createOffer(observer, MediaConstraints()) else peer.createAnswer(observer, MediaConstraints())
        if (!latch.await(10, TimeUnit.SECONDS)) throw IOException("WebRTC não respondeu")
        return result ?: throw IOException("WebRTC: ${error ?: "falha ao criar convite"}")
    }

    fun setDescription(peer: PeerConnection, sdp: SessionDescription, local: Boolean) {
        val latch = CountDownLatch(1)
        var error: String? = null
        val observer = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) = Unit

            override fun onSetSuccess() {
                latch.countDown()
            }

            override fun onCreateFailure(message: String?) = Unit

            override fun onSetFailure(message: String?) {
                error = message ?: "falha"
                latch.countDown()
            }
        }
        if (local) peer.setLocalDescription(observer, sdp) else peer.setRemoteDescription(observer, sdp)
        if (!latch.await(10, TimeUnit.SECONDS)) throw IOException("WebRTC não respondeu")
        error?.let { throw IOException("WebRTC: $it") }
    }

    /** Espera juntar os caminhos de rede (sem "trickle", para caber num arquivo só). */
    fun waitGathering(peer: PeerConnection) {
        val deadline = System.currentTimeMillis() + 6_000
        while (System.currentTimeMillis() < deadline) {
            if (peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) return
            Thread.sleep(100)
        }
    }

    /** Só endereços da rede de casa (e do próprio Hub) podem ser abertos pelo túnel. */
    fun isPrivate(host: String): Boolean = NetRules.isPrivate(host)

    private val retired = ConcurrentHashMap.newKeySet<PeerConnection>()

    /** Fecha e libera a memória da conexão, uma única vez e sem travar quem chamou. */
    fun retire(peer: PeerConnection) {
        if (!retired.add(peer)) return
        Thread({
            runCatching { peer.close() }
            // Os canais dela são liberados em ~3 s; só depois a conexão em si.
            runCatching { Thread.sleep(10_000) }
            runCatching { peer.dispose() }
            retired.remove(peer)
        }, "MeuCFTV-FimPeer").apply {
            isDaemon = true
            start()
        }
    }

    fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("meucftv_remote", Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences("meucftv_remote", Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("meucftv_remote", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
    }
}

/** Observador com tudo vazio; cada lado sobrescreve só o que usa. */
internal open class PeerObserver : PeerConnection.Observer {
    override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
    override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
    override fun onIceCandidate(candidate: IceCandidate?) = Unit
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
    override fun onAddStream(stream: MediaStream?) = Unit
    override fun onRemoveStream(stream: MediaStream?) = Unit
    override fun onDataChannel(channel: DataChannel?) = Unit
    override fun onRenegotiationNeeded() = Unit
    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
}

/** Liga um canal de dados WebRTC a um socket TCP, nos dois sentidos. */
internal class ChannelPipe(private val channel: DataChannel) {
    private val incoming = LinkedBlockingQueue<ByteArray>()
    private val closed = AtomicBoolean(false)
    private val opened = CountDownLatch(1)
    private val queuedBytes = java.util.concurrent.atomic.AtomicLong()

    @Volatile private var socket: Socket? = null

    init {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) = Unit

            override fun onStateChange() {
                when (channel.state()) {
                    DataChannel.State.OPEN -> opened.countDown()
                    DataChannel.State.CLOSING, DataChannel.State.CLOSED -> close()
                    else -> Unit
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                // Destino parado: desiste em vez de encher a memória do celular.
                if (queuedBytes.addAndGet(data.size.toLong()) > MAX_QUEUED) {
                    close()
                } else {
                    incoming.offer(data)
                }
            }
        })
        if (channel.state() == DataChannel.State.OPEN) opened.countDown()
    }

    /** Roda numa thread própria: conecta o socket e copia os dados até fechar. */
    fun pump(connect: () -> Socket) {
        try {
            val target = connect()
            socket = target
            if (closed.get()) {
                runCatching { target.close() }
                return
            }
            target.tcpNoDelay = true

            Thread({ writeLoop(target) }, "MeuCFTV-TunelEscrita").apply {
                isDaemon = true
                start()
            }

            if (!opened.await(15, TimeUnit.SECONDS)) throw IOException("canal não abriu")

            val input = target.getInputStream()
            val buffer = ByteArray(CHUNK)
            while (!closed.get()) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                while (!closed.get() && channel.bufferedAmount() > MAX_BUFFERED) Thread.sleep(4)
                if (closed.get()) break
                val sent = channel.send(DataChannel.Buffer(ByteBuffer.wrap(buffer.copyOf(read)), true))
                if (!sent) break
            }
        } catch (_: Exception) {
            // conexão encerrada
        } finally {
            close()
        }
    }

    private fun writeLoop(target: Socket) {
        try {
            val output = target.getOutputStream()
            while (!closed.get()) {
                val data = incoming.poll(1, TimeUnit.SECONDS) ?: continue
                output.write(data)
                queuedBytes.addAndGet(-data.size.toLong())
                if (incoming.isEmpty()) output.flush()
            }
        } catch (_: Exception) {
            close()
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        runCatching { channel.close() }
        Thread({
            Thread.sleep(3_000)
            runCatching { channel.unregisterObserver() }
            runCatching { channel.dispose() }
        }, "MeuCFTV-TunelFim").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private const val CHUNK = 16 * 1024
        private const val MAX_BUFFERED = 1_000_000L
        private const val MAX_QUEUED = 16_000_000L
    }
}

/**
 * Lado de quem assiste (ex.: o celular que você leva).
 * [route] devolve o endereço a usar: o da câmera, se ela responde, ou um túnel local.
 */
object RemoteAccess {
    @Volatile var status: String = "Pronto (no mesmo Wi‑Fi do Hub a conexão é direta)"
        private set

    @Volatile private var peer: PeerConnection? = null
    @Volatile private var peerState: PeerConnection.IceConnectionState? = null

    private val forwarders = ConcurrentHashMap<String, LocalForwarder>()
    private val tunnelPorts = ConcurrentHashMap.newKeySet<Int>()

    fun isTunnelPort(port: Int): Boolean = port in tunnelPorts

    /** Motivo da última falha do acesso remoto (null = sem falha). */
    @Volatile var lastFailure: String? = null
        private set

    /** Contexto do app, para PTZ e interfone acharem o túnel. */
    @Volatile var appContext: Context? = null

    /** Igual a [route], para quem não tem Context (PTZ, interfone). Fora da thread principal. */
    fun routeAny(host: String, port: Int): Pair<String, Int> {
        val context = appContext ?: return host to port
        return route(context, host.trim(), port)
    }

    /** Chamar fora da thread principal. */
    fun routeConfig(context: Context, config: CameraConfig): CameraConfig {
        val (host, port) = routeFor(context, config, config.rtspPort, config.publicRtspPort)
        return when {
            host == config.host.trim() && port == config.rtspPort -> config
            // Pela porta aberta no roteador: o ONVIF/PTZ também vai pela porta externa.
            host == config.publicTarget && port == config.publicRtspPort -> config.copy(
                host = host,
                rtspPort = port,
                onvifPort = if (config.publicOnvifPort > 0) config.publicOnvifPort else config.onvifPort
            )
            else -> config.copy(host = host, rtspPort = port)
        }
    }

    /**
     * Ordem: rede local → porta aberta no roteador (IP de internet/DDNS) → túnel pelo Hub.
     * [localPort] é a porta na rede da câmera; [publicPort] a do roteador (0 = sem).
     */
    fun routeFor(context: Context, config: CameraConfig, localPort: Int, publicPort: Int): Pair<String, Int> {
        val host = config.host.trim()
        lastFailure = null
        if (host.isBlank() || host == "127.0.0.1" || host == "localhost") return host to localPort
        // A câmera é deste próprio celular: nunca sai pela rede para falar consigo mesmo.
        if (PhoneCameraSync.isThisPhone(context, config)) return "127.0.0.1" to localPort
        if (reachable(host, localPort)) return host to localPort
        val target = config.publicTarget
        if (target != null && publicPort > 0) {
            status = "Conectando pela porta do roteador..."
            if (reachable(target, publicPort, 3_000)) {
                status = "Conectado pela porta do roteador"
                return target to publicPort
            }
        }
        return route(context, host, localPort, checkDirect = false)
    }

    /** Para PTZ e interfone (sem Context): mesma ordem do [routeFor]. */
    fun routeAnyFor(config: CameraConfig, localPort: Int, publicPort: Int): Pair<String, Int> {
        val context = appContext ?: return config.host.trim() to localPort
        return routeFor(context, config, localPort, publicPort)
    }

    fun route(context: Context, host: String, port: Int, checkDirect: Boolean = true): Pair<String, Int> {
        lastFailure = null
        if (host.isBlank() || host == "127.0.0.1" || host == "localhost") return host to port
        if (checkDirect && reachable(host, port)) return host to port
        if (!Rtc.isPrivate(host) || !Rtc.isEnabled(context)) return host to port
        if (!CloudStore(context).load().isConfigured) return host to port
        return try {
            val local = forwarder(context, host, port)
            // Liga ao Hub antes de o player começar (o player desiste em poucos segundos).
            ensurePeer(context)
            lastFailure = null
            "127.0.0.1" to local.port
        } catch (error: Exception) {
            status = "Falhou: ${error.message ?: error.javaClass.simpleName}"
            lastFailure = error.message ?: error.javaClass.simpleName
            host to port
        }
    }

    /** Teste pelo túnel mesmo em casa: pergunta ao servidor ao vivo do Hub. */
    fun test(context: Context): String {
        val started = System.currentTimeMillis()
        val local = forwarder(context, "127.0.0.1", PhoneLiveServer.PORT)
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", local.port), 3_000)
            socket.soTimeout = 15_000
            socket.getOutputStream().write(
                "OPTIONS rtsp://127.0.0.1:${PhoneLiveServer.PORT}${PhoneLiveServer.PATH} RTSP/1.0\r\nCSeq: 1\r\n\r\n"
                    .toByteArray(Charsets.UTF_8)
            )
            val line = socket.getInputStream().bufferedReader().readLine().orEmpty()
            val seconds = (System.currentTimeMillis() - started) / 1000.0
            return if (line.startsWith("RTSP/1.0")) {
                "Funcionou: o celular Hub respondeu pela internet em ${"%.1f".format(seconds)} s"
            } else {
                "A conexão com o Hub abriu, mas a câmera do celular Hub não respondeu " +
                    "(ligue \"Usar este celular como câmera\" nele)."
            }
        }
    }

    private fun reachable(host: String, port: Int, timeoutMs: Int = 1_200): Boolean =
        runCatching {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            true
        }.getOrDefault(false)

    private fun forwarder(context: Context, host: String, port: Int): LocalForwarder =
        forwarders.getOrPut("$host:$port") {
            LocalForwarder(context.applicationContext, host, port).also {
                tunnelPorts += it.port
            }
        }

    /** Última tentativa que falhou, para os outros quadros do mosaico não repetirem a espera. */
    private var failedAt = 0L
    private var failedReason = ""
    @Volatile private var attemptToken = Any()

    private fun connectedPeer(): PeerConnection? =
        peer?.takeIf {
            peerState == PeerConnection.IceConnectionState.CONNECTED ||
                peerState == PeerConnection.IceConnectionState.COMPLETED
        }

    internal fun ensurePeer(context: Context): PeerConnection {
        val askedAt = android.os.SystemClock.elapsedRealtime()
        synchronized(this) {
            connectedPeer()?.let { return it }
            // Oscilação rápida da rede: a conexão costuma voltar sozinha em segundos.
            val until = askedAt + 5_000L
            while (peer != null && peerState == PeerConnection.IceConnectionState.DISCONNECTED &&
                android.os.SystemClock.elapsedRealtime() < until
            ) {
                Thread.sleep(200)
                connectedPeer()?.let { return it }
            }
            // Outra câmera acabou de tentar (enquanto esta esperava) e não deu.
            if (failedAt > askedAt) throw IOException(failedReason)
            try {
                return connectPeer(context)
            } catch (error: Exception) {
                failedAt = android.os.SystemClock.elapsedRealtime()
                failedReason = error.message ?: error.javaClass.simpleName
                throw error
            }
        }
    }

    private fun connectPeer(context: Context): PeerConnection {
        peer?.let { Rtc.retire(it) }
        peer = null
        peerState = null
        val token = Any()
        attemptToken = token

        val cloud = CloudStore(context).load()
        if (!cloud.isConfigured) throw IOException("nuvem não configurada neste celular")
        val store = ClipStores.create(context, cloud)

        val connected = CountDownLatch(1)
        val observer = object : PeerObserver() {
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (attemptToken !== token) return // aviso atrasado de uma conexão antiga
                peerState = state
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        status = "Conectado ao celular Hub pela internet"
                        connected.countDown()
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> status = "Conexão com o Hub caiu; reconectando..."
                    PeerConnection.IceConnectionState.FAILED -> status = "Não deu para ligar direto ao Hub"
                    else -> Unit
                }
            }
        }

        val created = Rtc.factory(context).createPeerConnection(Rtc.config(), observer)
            ?: throw IOException("WebRTC indisponível neste celular")
        try {
            created.createDataChannel("ctrl", DataChannel.Init())

            // O Hub dá sinal nesta nuvem? Evita esperar à toa e explica o motivo.
            val signal = runCatching { store.getText(Rtc.ALIVE_FILE) }.getOrNull()
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            val isMine = signal?.optString("device") == Rtc.deviceId(context)
            if (isMine && HubPreferences(context).isEnabled()) {
                // Este celular é o Hub: não há outro para chamar.
                throw IOException("a câmera não respondeu na rede deste celular. Confira se ela está ligada e no mesmo Wi‑Fi.")
            }
            val alive = signal?.takeIf { !isMine }
            if (alive != null) {
                val last = alive.optLong("time")
                val minutes = (System.currentTimeMillis() - last) / 60_000L
                if (last > 0 && minutes >= 5) {
                    throw IOException(
                        "o celular Hub (${alive.optString("hub").ifBlank { "Hub" }}) não dá sinal desde " +
                            "${Rtc.clock(last)}. Ele está ligado, com internet e com o Hub ativo?"
                    )
                }
            }

            status = "Preparando conexão..."
            val offer = Rtc.createSdp(created, offer = true)
            Rtc.setDescription(created, offer, local = true)
            Rtc.waitGathering(created)

            val id = UUID.randomUUID().toString()
            val invitation = JSONObject()
                .put("id", id)
                .put("from", Rtc.deviceId(context))
                .put("time", System.currentTimeMillis())
                .put("sdp", created.localDescription.description)
                .toString()
            store.putText(Rtc.OFFER_FILE, invitation)

            status = "Chamando o celular Hub..."
            var answer: JSONObject? = null
            val deadline = System.currentTimeMillis() + 30_000
            var checkAt = System.currentTimeMillis() + 9_000
            while (answer == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(1_000)
                if (System.currentTimeMillis() > checkAt) {
                    checkAt += 9_000
                    // Dois celulares chamando juntos: se o convite do outro ficou no lugar, manda de novo.
                    runCatching {
                        val there = store.getText(Rtc.OFFER_FILE)?.let { JSONObject(it).optString("id") }
                        if (there != id) store.putText(Rtc.OFFER_FILE, invitation)
                    }
                }
                answer = runCatching { store.getText(Rtc.ANSWER_FILE) }.getOrNull()
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
                    ?.takeIf { it.optString("id") == id }
            }
            if (answer == null) {
                throw IOException(
                    if (alive == null) {
                        "nenhum Hub respondeu na nuvem deste celular (${Rtc.cloudLabel(cloud)}). " +
                            "O celular de casa precisa usar a MESMA nuvem e a mesma conta, com o Hub ligado."
                    } else {
                        "o celular Hub não respondeu. Abra o MeuCFTV nele e confira a internet."
                    }
                )
            }

            Rtc.setDescription(
                created,
                SessionDescription(SessionDescription.Type.ANSWER, answer.getString("sdp")),
                local = false
            )
            status = "Ligando ao Hub (${answer.optString("hub").ifBlank { "Hub" }})..."

            if (!connected.await(20, TimeUnit.SECONDS)) {
                throw IOException("não deu para ligar direto ao Hub por esta rede")
            }
            peer = created
            return created
        } catch (error: Exception) {
            Rtc.retire(created)
            status = "Falhou: ${error.message ?: error.javaClass.simpleName}"
            throw error
        }
    }

    /** Porta local neste celular que leva até [host]:[port] na casa. */
    private class LocalForwarder(
        private val context: Context,
        private val host: String,
        private val targetPort: Int
    ) {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort

        init {
            Thread({ acceptLoop() }, "MeuCFTV-Tunel-$host").apply {
                isDaemon = true
                start()
            }
        }

        private fun acceptLoop() {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread({ bridge(client) }, "MeuCFTV-TunelCliente").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        private fun bridge(client: Socket) {
            try {
                val connection = RemoteAccess.ensurePeer(context)
                val channel = connection.createDataChannel(
                    "tcp:$host:$targetPort",
                    DataChannel.Init().apply { ordered = true }
                ) ?: throw IOException("canal não criado")
                ChannelPipe(channel).pump { client }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }
}

/**
 * Lado do celular Hub: atende os convites da nuvem e abre, na rede de casa,
 * as conexões pedidas pelos túneis.
 */
object RemoteAccessHost {
    /**
     * Abre a conexão pedida por um celular de fora. A câmera do próprio Hub é sempre
     * alcançada por 127.0.0.1: o celular de fora pode ter um IP antigo do Hub (o roteador
     * troca o IP depois de reiniciar ou de uma queda de energia).
     */
    private fun connectTarget(host: String, port: Int): Socket {
        val own = runCatching { HubNetworkInfo.addresses().map { it.address }.toSet() }.getOrDefault(emptySet())
        val livePort = port == PhoneLiveServer.PORT && PhoneLiveServer.isRunning
        // A câmera mudou de IP na casa e o celular de fora ainda tem o antigo.
        val moved = appContext?.let { CameraMoves.resolve(it, host) }
        if (moved != null) {
            return Socket().apply { connect(InetSocketAddress(moved, port), 4_000) }
        }
        if (livePort && (host in own || host == "127.0.0.1")) {
            return Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 3_000) }
        }
        return try {
            Socket().apply { connect(InetSocketAddress(host, port), 4_000) }
        } catch (error: IOException) {
            if (!livePort) throw error
            Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 3_000) }
        }
    }

    @Volatile var status: String = "Desligado"
        private set

    private val running = AtomicBoolean(false)
    /** Muda a cada liga/desliga: a thread antiga percebe e sai, mesmo presa na rede. */
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var appContext: Context? = null
    @Volatile private var worker: Thread? = null
    private val peers = CopyOnWriteArrayList<PeerConnection>()

    fun start(context: Context, hubName: () -> String) {
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        appContext = app
        val turn = generation.incrementAndGet()
        worker = Thread({ loop(app, turn, hubName) }, "MeuCFTV-AcessoRemoto").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        generation.incrementAndGet()
        runCatching { worker?.interrupt() }
        worker = null
        peers.forEach { Rtc.retire(it) }
        peers.clear()
        status = "Desligado"
    }

    private fun loop(context: Context, turn: Int, hubName: () -> String) {
        var lastId = ""
        var lastAlive = 0L
        var storeKey = ""
        var store: ClipStore? = null
        val me = Rtc.deviceId(context)
        status = "Pronto para receber conexões"

        while (running.get() && generation.get() == turn) {
            try {
                if (!Rtc.isEnabled(context)) {
                    status = "Desligado nas configurações"
                    Thread.sleep(10_000)
                    continue
                }
                val cloud = CloudStore(context).load()
                if (!cloud.isConfigured) {
                    status = "Sem nuvem configurada: o acesso remoto precisa dela"
                    Thread.sleep(10_000)
                    continue
                }
                val key = "${cloud.provider}|${cloud.bucket}|${cloud.driveEmail}"
                val cached = store
                val activeStore = if (key == storeKey && cached != null) {
                    cached
                } else {
                    ClipStores.create(context, cloud).also {
                        store = it
                        storeKey = key
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastAlive > ALIVE_EVERY_MS) {
                    runCatching {
                        activeStore.putText(
                            Rtc.ALIVE_FILE,
                            JSONObject()
                                .put("time", now)
                                .put("hub", hubName())
                                .put("device", me)
                                .toString()
                        )
                        lastAlive = now
                    }
                }

                val offer = activeStore.getText(Rtc.OFFER_FILE)?.let { runCatching { JSONObject(it) }.getOrNull() }
                val id = offer?.optString("id").orEmpty()
                if (offer != null && id.isNotBlank() && id != lastId) {
                    lastId = id
                    val fresh = System.currentTimeMillis() - offer.optLong("time") < 10 * 60_000L
                    if (offer.optString("from") != me && fresh) {
                        answer(context, activeStore, offer, hubName())
                    }
                }
                Thread.sleep(POLL_MS)
            } catch (_: InterruptedException) {
                break
            } catch (error: Exception) {
                status = "Erro ao verificar convites: ${error.message ?: error.javaClass.simpleName}"
                runCatching { Thread.sleep(10_000) }
            }
        }
    }

    private fun answer(context: Context, store: ClipStore, offer: JSONObject, hubName: String) {
        val observer = object : PeerObserver() {
            var self: PeerConnection? = null

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED ->
                        status = "Celular assistindo pela internet • ${peers.size} conexão(ões)"
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        self?.let { peer ->
                            peers.remove(peer)
                            Rtc.retire(peer)
                        }
                        status = "Pronto para receber conexões"
                    }
                    else -> Unit
                }
            }

            override fun onDataChannel(channel: DataChannel?) {
                if (channel == null) return
                val label = channel.label()
                if (!label.startsWith("tcp:")) return
                val parts = label.removePrefix("tcp:").split(":")
                val host = parts.getOrNull(0).orEmpty()
                val port = parts.getOrNull(1)?.toIntOrNull() ?: -1
                val pipe = ChannelPipe(channel)
                val cameras = runCatching {
                    CameraRegistry(context).list()
                        .flatMap { listOf(it.config.host to it.config.rtspPort, it.config.host to it.config.onvifPort) }
                        .toSet()
                }.getOrDefault(emptySet())
                if (!NetRules.tunnelAllowed(host, port, cameras, PhoneLiveServer.PORT)) {
                    pipe.close()
                    return
                }
                Thread({
                    pipe.pump { connectTarget(host, port) }
                }, "MeuCFTV-TunelHub").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        val peer = Rtc.factory(context).createPeerConnection(Rtc.config(), observer) ?: return
        observer.self = peer
        try {
            Rtc.setDescription(
                peer,
                SessionDescription(SessionDescription.Type.OFFER, offer.getString("sdp")),
                local = false
            )
            val answer = Rtc.createSdp(peer, offer = false)
            Rtc.setDescription(peer, answer, local = true)
            Rtc.waitGathering(peer)
            store.putText(
                Rtc.ANSWER_FILE,
                JSONObject()
                    .put("id", offer.getString("id"))
                    .put("hub", hubName)
                    .put("time", System.currentTimeMillis())
                    .put("sdp", peer.localDescription.description)
                    .toString()
            )
            peers += peer
            while (peers.size > MAX_PEERS) {
                Rtc.retire(peers.removeAt(0))
            }
            status = "Respondeu a um celular; conectando..."
        } catch (error: Exception) {
            Rtc.retire(peer)
            status = "Falha ao responder: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private const val POLL_MS = 3_000L
    private const val ALIVE_EVERY_MS = 60_000L
    private const val MAX_PEERS = 4
}
