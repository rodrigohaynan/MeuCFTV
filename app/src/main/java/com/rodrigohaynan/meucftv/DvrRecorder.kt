package com.rodrigohaynan.meucftv

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import com.alexvas.rtsp.RtspClient
import com.alexvas.utils.NetUtils
import com.alexvas.utils.VideoCodecUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Status compartilhado entre o serviço Hub e a tela. */
object DvrStatus {
    @Volatile var recorder: String = ""
    @Volatile var uploader: String = ""

    fun summary(): String =
        listOf(recorder, uploader).filter { it.isNotBlank() }.joinToString("\n")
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
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)

    @Volatile
    private var sessionStop: AtomicBoolean? = null

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var currentSocket: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        outbox.mkdirs()
        // Arquivos .part são restos de uma sessão interrompida e não têm índice MP4.
        outbox.listFiles()
            ?.filter { it.name.endsWith(".part") }
            ?.forEach { runCatching { it.delete() } }

        worker = Thread({ loop() }, "MeuCFTV-DVR").apply { start() }
    }

    fun stop() {
        running.set(false)
        sessionStop?.set(true)
        runCatching { currentSocket?.close() }
        val thread = worker
        worker = null
        runCatching { thread?.interrupt() }
        runCatching { thread?.join(3_000) }
    }

    private fun loop() {
        var failures = 0
        while (running.get()) {
            val wroteFrames = runSession()
            if (!running.get()) break

            failures = if (wroteFrames) 0 else failures + 1
            val waitMs = (5_000L * (failures + 1)).coerceAtMost(60_000L)
            onStatus("DVR: reconectando à câmera em ${waitMs / 1000}s")

            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                // stop() interrompe a espera.
            }
        }
        onStatus("DVR parado")
    }

    private fun streamPath(): String {
        val path = if (cloud.useSubStream) "/onvif2" else camera.rtspPath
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

        try {
            onStatus("DVR: conectando em ${camera.host}${streamPath()}")

            socket = NetUtils.createSocketAndConnect(camera.host, camera.rtspPort, 7_000)
            currentSocket = socket

            val listener = object : RtspClient.RtspClientListener {
                override fun onRtspConnecting() = Unit

                override fun onRtspConnected(sdpInfo: RtspClient.SdpInfo) {
                    val video = sdpInfo.videoTrack
                        ?: throw IOException("A câmera não retornou trilha de vídeo")
                    writer.configure(video)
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
                ) = Unit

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
                .requestAudio(false)
                .requestApplication(false)
                .withDebug(false)
                .withUserAgent("MeuCFTV-DVR/0.5")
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

/**
 * Junta as NALs de cada quadro (mesmo timestamp) e grava em MP4 com MediaMuxer,
 * trocando de arquivo no primeiro quadro-chave depois de [segmentSeconds].
 *
 * Observação: o timestamp entregue pela biblioteca RTSP vem em microssegundos
 * (timestamp RTP de 90 kHz × 11,11), apesar do nome "Msec" na biblioteca.
 */
internal class SegmentWriter(
    private val outbox: File,
    private val slug: String,
    private val segmentSeconds: Int,
    private val onStatus: (String) -> Unit
) {
    var framesWritten = 0L
        private set

    var description = ""
        private set

    private var format: MediaFormat? = null
    private var isH265 = false

    private var muxer: MediaMuxer? = null
    private var track = -1
    private var partFile: File? = null
    private var finalFile: File? = null
    private var segmentStartUs = 0L
    private var lastPtsUs = -1L
    private var samplesInSegment = 0

    // Quadro sendo montado.
    private val pending = ByteArrayOutputStream(256 * 1024)
    private var pendingTimestampUs = Long.MIN_VALUE
    private var pendingKey = false

    fun configure(video: RtspClient.VideoTrack) {
        isH265 = video.videoCodec == RtspClient.VIDEO_CODEC_H265

        val sps = video.sps ?: throw IOException("A câmera não enviou SPS no SDP")
        val pps = video.pps ?: throw IOException("A câmera não enviou PPS no SDP")

        val size = runCatching {
            VideoCodecUtils.getWidthHeightFromArray(sps, 0, sps.size, isH265)
        }.getOrNull() ?: Pair(1920, 1080)

        format = if (isH265) {
            val vps = video.vps ?: throw IOException("A câmera não enviou VPS no SDP")
            MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                size.first,
                size.second
            ).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(vps) + withStartCode(sps) + withStartCode(pps)))
            }
        } else {
            MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                size.first,
                size.second
            ).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)))
                setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(pps)))
            }
        }

        description = "${if (isH265) "H.265" else "H.264"} ${size.first}x${size.second}"
    }

    fun onNalUnit(data: ByteArray, offset: Int, length: Int, timestampUs: Long) {
        if (format == null) return

        if (pendingTimestampUs != Long.MIN_VALUE && timestampUs != pendingTimestampUs) {
            flushFrame()
        }

        if (pending.size() == 0) {
            pendingTimestampUs = timestampUs
            pendingKey = false
        }

        val key = VideoCodecUtils.isAnyKeyFrame(data, offset, length, isH265)
        appendWithoutParameterSets(data, offset, length)
        if (key) pendingKey = true
    }

    fun close() {
        runCatching { flushFrame() }
        finishSegment()
    }

    private fun flushFrame() {
        if (pending.size() == 0) {
            pendingTimestampUs = Long.MIN_VALUE
            return
        }

        val sample = pending.toByteArray()
        val timestampUs = pendingTimestampUs
        val key = pendingKey
        pending.reset()
        pendingTimestampUs = Long.MIN_VALUE
        pendingKey = false

        writeSample(sample, timestampUs, key)
    }

    private fun writeSample(sample: ByteArray, timestampUs: Long, key: Boolean) {
        val fmt = format ?: return

        if (muxer != null) {
            val elapsedUs = timestampUs - segmentStartUs
            val jumped = elapsedUs < 0 || elapsedUs > segmentSeconds * 4_000_000L
            if (jumped || (key && elapsedUs >= segmentSeconds * 1_000_000L)) {
                // Fim do clipe (ou o relógio RTP voltou / deu salto).
                finishSegment()
            }
        }

        if (muxer == null) {
            if (!key) return
            openSegment(fmt, timestampUs)
        }

        val activeMuxer = muxer ?: return

        var ptsUs = (timestampUs - segmentStartUs).coerceAtLeast(0L)
        if (ptsUs <= lastPtsUs) ptsUs = lastPtsUs + 1L
        lastPtsUs = ptsUs

        val info = MediaCodec.BufferInfo().apply {
            set(0, sample.size, ptsUs, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        }

        try {
            activeMuxer.writeSampleData(track, ByteBuffer.wrap(sample), info)
            samplesInSegment++
            framesWritten++
        } catch (error: Exception) {
            onStatus("DVR: erro ao gravar quadro (${error.message ?: "?"})")
            finishSegment()
        }
    }

    private fun openSegment(fmt: MediaFormat, timestampUs: Long) {
        outbox.mkdirs()
        val now = Date()
        var name = DvrKeys.localName(slug, now)
        var attempt = 1
        while (File(outbox, name).exists() || File(outbox, "$name.part").exists()) {
            name = DvrKeys.localName(slug, now, attempt++)
        }
        val target = File(outbox, name)
        val part = File(outbox, "$name.part")

        val newMuxer = MediaMuxer(part.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        track = newMuxer.addTrack(fmt)
        newMuxer.start()

        muxer = newMuxer
        partFile = part
        finalFile = target
        segmentStartUs = timestampUs
        lastPtsUs = -1L
        samplesInSegment = 0
    }

    private fun finishSegment() {
        val activeMuxer = muxer ?: return
        val part = partFile
        val target = finalFile
        val samples = samplesInSegment

        muxer = null
        partFile = null
        finalFile = null
        samplesInSegment = 0

        var ok = false
        try {
            if (samples > 0) {
                activeMuxer.stop()
                ok = true
            }
        } catch (error: Exception) {
            onStatus("DVR: clipe descartado (${error.message ?: "erro ao fechar"})")
        } finally {
            runCatching { activeMuxer.release() }
        }

        if (ok && part != null && target != null && part.renameTo(target)) {
            onStatus("DVR: clipe ${clock()} pronto ($description)")
        } else {
            runCatching { part?.delete() }
        }
    }

    /** Remove SPS/PPS/VPS/AUD do quadro (já estão no cabeçalho do MP4). */
    private fun appendWithoutParameterSets(data: ByteArray, offset: Int, length: Int) {
        val end = offset + length
        val starts = ArrayList<Int>()
        var i = offset
        while (i + 3 <= end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                (data[i + 2].toInt() == 1 ||
                    (i + 4 <= end && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1))
            ) {
                starts += i
                i += if (data[i + 2].toInt() == 1) 3 else 4
            } else {
                i++
            }
        }

        if (starts.isEmpty()) {
            // Sem código de início: grava como uma NAL única.
            pending.write(START_CODE)
            pending.write(data, offset, length)
            return
        }

        for (index in starts.indices) {
            val nalStart = starts[index]
            val nalEnd = if (index + 1 < starts.size) starts[index + 1] else end
            val prefix = if (data[nalStart + 2].toInt() == 1) 3 else 4
            val headerPos = nalStart + prefix
            if (headerPos >= nalEnd) continue

            val header = data[headerPos].toInt() and 0xFF
            val skip = if (isH265) {
                val type = (header shr 1) and 0x3F
                type in 32..35 // VPS, SPS, PPS, AUD
            } else {
                val type = header and 0x1F
                type == 7 || type == 8 || type == 9 // SPS, PPS, AUD
            }
            if (skip) continue

            pending.write(START_CODE)
            pending.write(data, headerPos, nalEnd - headerPos)
        }
    }

    private fun clock(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        private fun withStartCode(nal: ByteArray): ByteArray {
            val hasStart = nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
                (nal[2].toInt() == 1 || (nal[2].toInt() == 0 && nal[3].toInt() == 1))
            return if (hasStart) nal else START_CODE + nal
        }
    }
}
