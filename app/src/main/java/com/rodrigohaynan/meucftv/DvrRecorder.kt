package com.rodrigohaynan.meucftv

import android.os.SystemClock
import com.alexvas.rtsp.RtspClient
import com.alexvas.utils.NetUtils
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Status compartilhado entre o serviço Hub e a tela. */
object DvrStatus {
    @Volatile var recorder: String = ""
    @Volatile var uploader: String = ""

    private val cameras = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun setCamera(name: String, message: String) {
        cameras[name] = message.removePrefix("DVR: ")
    }

    fun clearCameras() = cameras.clear()

    /** Linha de falta de energia (vazia fora dela). */
    @Volatile var outage = ""

    fun summary(): String =
        (listOf(outage, recorder) + cameras.toSortedMap().map { "${it.key}: ${it.value}" } + listOf(uploader))
            .filter { it.isNotBlank() }
            .joinToString("\n")
}

/**
 * Grava a câmera 24h em clipes MP4 curtos (sem recodificar) dentro de [outbox].
 * Cada clipe só aparece com extensão .mp4 depois de fechado; o [DvrUploader]
 * envia esses arquivos para a nuvem.
 */
class DvrRecorder(
    private val camera: CameraConfig,
    private val cloud: CloudConfig,
    private val outbox: File,
    /** A câmera não responde nem à conexão há várias tentativas (pode ter mudado de IP). */
    private val onUnreachable: () -> Unit = {},
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var sessionStop: AtomicBoolean? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var currentSocket: Socket? = null

    @Volatile
    private var connected = false

    fun start() {
        if (!running.compareAndSet(false, true)) return

        outbox.mkdirs()
        worker = Thread({ loop() }, "MeuCFTV-DVR").apply { start() }
    }

    /** Manda parar sem esperar; o clipe em andamento é fechado pela própria thread. */
    fun requestStop() {
        running.set(false)
        sessionStop?.set(true)
        runCatching { currentSocket?.close() }
        runCatching { worker?.interrupt() }
    }

    fun awaitStop(deadlineElapsedMs: Long) {
        val left = deadlineElapsedMs - SystemClock.elapsedRealtime()
        if (left > 0) runCatching { worker?.join(left) }
        worker = null
    }

    private fun loop() {
        var failures = 0
        var unreachable = 0
        while (running.get()) {
            connected = false
            val wroteFrames = runSession()
            if (!running.get()) break

            failures = if (wroteFrames) 0 else failures + 1
            unreachable = if (connected) 0 else unreachable + 1
            if (unreachable >= 3) onUnreachable()
            val waitMs = (5_000L * (failures + 1)).coerceAtMost(60_000L)
            onStatus("DVR: reconectando à câmera em ${waitMs / 1000}s")

            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                // stop() interrompe a espera.
            }
        }
    }

    private fun streamPath(): String {
        val path = if (cloud.useSubStream) camera.subStreamPath ?: camera.mainStreamPath else camera.mainStreamPath
        return if (path.startsWith("/")) path else "/$path"
    }

    /** Uma conexão RTSP. Retorna true se gravou algum quadro. */
    private fun runSession(): Boolean {
        val stop = AtomicBoolean(false)
        sessionStop = stop

        val lastFrameAt = AtomicLong(SystemClock.elapsedRealtime())
        val writer = SegmentWriter(
            outbox = outbox,
            slug = cameraSlug(camera.name),
            segmentSeconds = cloud.segmentSeconds.coerceIn(10, 300),
            motionSensitivity = cloud.motionSensitivity,
            onStatus = onStatus
        )

        val watchdog = Thread({
            while (!stop.get()) {
                try {
                    Thread.sleep(3_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (SystemClock.elapsedRealtime() - lastFrameAt.get() > 20_000L) {
                    onStatus("DVR: câmera sem imagem há 20s, reconectando")
                    stop.set(true)
                    runCatching { currentSocket?.close() }
                }
            }
        }, "MeuCFTV-DVR-Watchdog")

        var socket: Socket? = null

        // O SDP lido pela biblioteca nem sempre identifica o áudio das Yoosee
        // (ex.: G.711 sem rtpmap). O mesmo leitor da gravação manual acerta.
        val probedAudio: RtspClient.AudioTrack? = if (cloud.recordAudio && running.get()) {
            runCatching {
                RtspSdpProbe.probe(camera.copy(rtspPath = streamPath())).audio
            }.getOrNull()?.let { audio ->
                val codec = when (audio.codec) {
                    RtspSdpProbe.AudioCodec.AAC -> RtspClient.AUDIO_CODEC_AAC
                    RtspSdpProbe.AudioCodec.PCMU -> RtspClient.AUDIO_CODEC_G711_ULAW
                    RtspSdpProbe.AudioCodec.PCMA -> RtspClient.AUDIO_CODEC_G711_ALAW
                    RtspSdpProbe.AudioCodec.UNKNOWN -> -1
                }
                if (codec < 0) {
                    null
                } else {
                    RtspClient.AudioTrack().also { track ->
                        track.audioCodec = codec
                        track.sampleRateHz = audio.sampleRate
                        track.channels = audio.channels
                        track.config = audio.codecConfig
                    }
                }
            }
        } else {
            null
        }

        try {
            onStatus("DVR: conectando em ${camera.host}${streamPath()}")

            socket = NetUtils.createSocketAndConnect(camera.host, camera.rtspPort, 7_000)
            currentSocket = socket
            connected = true

            val listener = object : RtspClient.RtspClientListener {
                override fun onRtspConnecting() = Unit

                override fun onRtspConnected(sdpInfo: RtspClient.SdpInfo) {
                    val video = sdpInfo.videoTrack
                        ?: throw IOException("A câmera não retornou trilha de vídeo")
                    writer.configure(video)
                    writer.configureAudio(probedAudio ?: sdpInfo.audioTrack, cloud.recordAudio)
                    lastFrameAt.set(SystemClock.elapsedRealtime())
                    onStatus("DVR: gravando ${writer.description}")
                }

                override fun onRtspVideoNalUnitReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    if (length <= 0) return
                    lastFrameAt.set(SystemClock.elapsedRealtime())
                    writer.onNalUnit(data, offset, length, timestamp)
                }

                override fun onRtspAudioSampleReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    if (length > 0) writer.onAudio(data, offset, length)
                }

                override fun onRtspApplicationDataReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) = Unit

                override fun onRtspDisconnecting() = Unit
                override fun onRtspDisconnected() = Unit

                override fun onRtspFailedUnauthorized() {
                    onStatus("DVR: usuário ou senha RTSP inválidos")
                    stop.set(true)
                }

                override fun onRtspFailed(message: String?) {
                    onStatus("DVR: falha RTSP (${message ?: "erro desconhecido"})")
                    stop.set(true)
                }
            }

            val uri = "rtsp://${camera.host}:${camera.rtspPort}${streamPath()}"

            val client = RtspClient.Builder(socket, uri, stop, listener)
                .requestVideo(true)
                .requestAudio(cloud.recordAudio)
                .requestApplication(false)
                .withDebug(false)
                .withUserAgent("MeuCFTV-DVR/0.6")
                .withCredentials(camera.rtspUser, camera.password)
                .build()

            watchdog.start()
            client.execute()
        } catch (error: Exception) {
            onStatus("DVR: erro (${error.message ?: error.javaClass.simpleName})")
        } finally {
            stop.set(true)
            runCatching { watchdog.interrupt() }
            runCatching { NetUtils.closeSocket(socket) }
            currentSocket = null
            writer.close()
        }

        return writer.framesWritten > 0
    }
}
