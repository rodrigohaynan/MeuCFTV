package com.rodrigohaynan.meucftv

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import com.alexvas.rtsp.RtspClient
import com.alexvas.utils.VideoCodecUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Detecta movimento sem decodificar o vídeo: quando algo se mexe na cena,
 * os quadros P comprimidos ficam bem maiores do que o normal da câmera.
 *
 * sensibilidade: 0 = desligada, 1 = baixa, 2 = média, 3 = alta.
 */
internal class MotionDetector(private val sensitivity: Int) {
    private var baseline = 0.0
    private var fast = 0.0
    private var frames = 0

    fun onPFrame(size: Int): Boolean {
        if (sensitivity <= 0) return false

        val value = size.toDouble()
        frames++
        if (frames == 1) {
            baseline = value
            fast = value
            return false
        }

        fast += (value - fast) * 0.3

        val factor = when (sensitivity) {
            1 -> 3.0
            2 -> 2.2
            else -> 1.6
        }

        val moving = frames > WARMUP_FRAMES &&
            fast > baseline * factor &&
            fast - baseline > MIN_DELTA_BYTES

        // Aprende devagar durante o movimento para não "acostumar" com ele.
        baseline += (value - baseline) * (if (moving) 0.002 else 0.02)
        return moving
    }

    companion object {
        const val WARMUP_FRAMES = 150
        const val MIN_DELTA_BYTES = 400.0
        const val FRAMES_FOR_MOTION_CLIP = 8
    }
}

/**
 * Junta as NALs de cada quadro (mesmo timestamp) e grava em MP4 com MediaMuxer,
 * trocando de arquivo no primeiro quadro-chave depois de [segmentSeconds].
 * Grava também o áudio (AAC direto ou G.711 convertido para AAC) e marca
 * no nome do arquivo os clipes com movimento ("_mov").
 *
 * Observação: o timestamp de vídeo entregue pela biblioteca RTSP vem em
 * microssegundos (RTP 90 kHz × 11,11), apesar do nome "Msec" na biblioteca.
 */
internal class SegmentWriter(
    private val outbox: File,
    private val slug: String,
    private val segmentSeconds: Int,
    motionSensitivity: Int = 0,
    private val orientationHint: Int = 0,
    /** Falta de energia: marca os clipes com "_queda". */
    private val outage: Boolean = false,
    /** O movimento vem de fora ([noteMotion]), pela análise da imagem. */
    private val externalMotion: Boolean = false,
    private val onStatus: (String) -> Unit
) {
    var framesWritten = 0L
        private set

    val description: String
        get() = videoLabel.ifBlank { "detectando vídeo" } + audioLabel

    // Codec e parâmetros do vídeo. As Yoosee mandam H.265 mas o SDP nem sempre
    // diz isso direito, então o codec é descoberto pelos próprios quadros.
    private enum class VideoCodec { UNKNOWN, AVC, HEVC }

    private var codec = VideoCodec.UNKNOWN
    private var hevcVps: ByteArray? = null
    private var hevcSps: ByteArray? = null
    private var hevcPps: ByteArray? = null
    private var avcSps: ByteArray? = null
    private var avcPps: ByteArray? = null
    private var seenVps: ByteArray? = null
    private var seenHevcSps: ByteArray? = null
    private var seenHevcPps: ByteArray? = null
    private var seenAvcSps: ByteArray? = null
    private var seenAvcPps: ByteArray? = null
    private var format: MediaFormat? = null
    private var formatKey = ""
    private var segmentFormatKey = ""
    private var videoLabel = ""
    private var audioLabel = ""

    private var muxer: MediaMuxer? = null
    private var track = -1
    private var partFile: File? = null
    private var finalFile: File? = null
    private var segmentStartUs = 0L
    private var lastPtsUs = -1L
    private var samplesInSegment = 0

    // Quadro de vídeo sendo montado.
    private val pending = ByteArrayOutputStream(256 * 1024)
    private var pendingTimestampUs = Long.MIN_VALUE

    // Movimento.
    private val motion = MotionDetector(motionSensitivity)
    private var motionFramesInSegment = 0

    // Áudio.
    private enum class AudioMode { NONE, AAC, ULAW, ALAW }

    private var audioMode = AudioMode.NONE
    private var audioFormat: MediaFormat? = null
    private var audioSampleRate = 8_000
    private var audioChannels = 1
    private var aacEncoder: MediaCodec? = null
    private var encoderPtsUs = 0L
    private var lastAudioAtMs = 0L
    private var audioTrack = -1
    private var audioFramesInSegment = 0L
    private var audioOffsetUs = Long.MIN_VALUE
    private var segmentStartWallUs = 0L
    private val encoderInfo = MediaCodec.BufferInfo()

    /** Dicas do SDP (ou do codificador do celular). Os quadros podem corrigir depois. */
    @Synchronized
    fun configure(video: RtspClient.VideoTrack) {
        val sps = video.sps
        val pps = video.pps
        val vps = video.vps

        if (video.videoCodec == RtspClient.VIDEO_CODEC_H265 && vps != null && sps != null && pps != null) {
            hevcVps = withStartCode(vps)
            hevcSps = withStartCode(sps)
            hevcPps = withStartCode(pps)
            if (codec == VideoCodec.UNKNOWN) codec = VideoCodec.HEVC
        } else if (video.videoCodec == RtspClient.VIDEO_CODEC_H264 && sps != null && pps != null) {
            avcSps = withStartCode(sps)
            avcPps = withStartCode(pps)
            if (codec == VideoCodec.UNKNOWN) codec = VideoCodec.AVC
        }
    }

    @Synchronized
    fun configureAudio(audio: RtspClient.AudioTrack?, enabled: Boolean) {
        releaseEncoder()
        audioMode = AudioMode.NONE
        audioFormat = null
        audioLabel = ""
        if (!enabled || audio == null) return

        audioSampleRate = audio.sampleRateHz.takeIf { it > 0 } ?: 8_000
        audioChannels = audio.channels.coerceIn(1, 2)

        val mode = when (audio.audioCodec) {
            RtspClient.AUDIO_CODEC_AAC -> AudioMode.AAC
            RtspClient.AUDIO_CODEC_G711_ULAW -> AudioMode.ULAW
            RtspClient.AUDIO_CODEC_G711_ALAW -> AudioMode.ALAW
            else -> AudioMode.NONE
        }
        if (mode == AudioMode.NONE) return

        val csd = if (mode == AudioMode.AAC) {
            audio.config ?: makeAacCsd(audioSampleRate, audioChannels)
        } else {
            makeAacCsd(audioSampleRate, audioChannels)
        }

        if (mode != AudioMode.AAC) {
            val encoderFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                audioSampleRate,
                audioChannels
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 24_000 * audioChannels)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }

            aacEncoder = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }.getOrNull()

            if (aacEncoder == null) {
                onStatus("DVR: não foi possível converter o áudio; gravando só vídeo")
                return
            }
            encoderPtsUs = 0L
        }

        audioFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            audioSampleRate,
            audioChannels
        ).apply {
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }
        audioMode = mode

        val codecName = when (mode) {
            AudioMode.AAC -> "AAC"
            AudioMode.ULAW, AudioMode.ALAW -> "G.711→AAC"
            AudioMode.NONE -> ""
        }
        audioLabel = " + áudio $codecName"
    }

    @Synchronized
    fun onNalUnit(data: ByteArray, offset: Int, length: Int, timestampUs: Long) {
        if (pendingTimestampUs != Long.MIN_VALUE && timestampUs != pendingTimestampUs) {
            flushFrame()
        }

        if (pending.size() == 0) {
            pendingTimestampUs = timestampUs
        }

        for (range in nalRanges(data, offset, length)) {
            val start = range[0]
            val end = range[1]
            if (end <= start) continue
            inspectNal(data, start, end)
            pending.write(START_CODE)
            pending.write(data, start, end - start)
        }
    }

    @Synchronized
    fun onAudio(data: ByteArray, offset: Int, length: Int) {
        if (audioMode == AudioMode.NONE) return
        lastAudioAtMs = SystemClock.elapsedRealtime()

        try {
            when (audioMode) {
                AudioMode.AAC -> writeAudioFrame(data.copyOfRange(offset, offset + length))
                AudioMode.ULAW, AudioMode.ALAW -> {
                    val pcm = G711.decode(data, offset, length, audioMode == AudioMode.ULAW)
                    feedEncoder(pcm)
                }
                AudioMode.NONE -> Unit
            }
        } catch (error: Exception) {
            onStatus("DVR: áudio desativado (${error.message ?: "erro"})")
            releaseEncoder()
            audioMode = AudioMode.NONE
        }
    }

    /** A análise da imagem viu movimento agora: marca o clipe atual. */
    @Synchronized
    fun noteMotion() {
        if (muxer != null) motionFramesInSegment = MotionDetector.FRAMES_FOR_MOTION_CLIP
    }

    @Synchronized
    fun close() {
        runCatching { flushFrame() }
        finishSegment()
        releaseEncoder()
    }

    private fun flushFrame() {
        if (pending.size() == 0) {
            pendingTimestampUs = Long.MIN_VALUE
            return
        }

        val raw = pending.toByteArray()
        val timestampUs = pendingTimestampUs
        pending.reset()
        pendingTimestampUs = Long.MIN_VALUE

        if (codec == VideoCodec.UNKNOWN) return

        val out = ByteArrayOutputStream(raw.size)
        var key = false
        for (range in nalRanges(raw, 0, raw.size)) {
            val start = range[0]
            val end = range[1]
            if (end <= start) continue
            val header = raw[start].toInt() and 0xFF
            if (codec == VideoCodec.HEVC) {
                val type = (header shr 1) and 0x3F
                if (type in 32..35) continue // VPS, SPS, PPS, AUD
                if (type in 16..21) key = true
            } else {
                val type = header and 0x1F
                if (type == 7 || type == 8 || type == 9) continue // SPS, PPS, AUD
                if (type == 5) key = true
            }
            out.write(START_CODE)
            out.write(raw, start, end - start)
        }

        if (out.size() == 0) return
        writeSample(out.toByteArray(), timestampUs, key)
    }

    private fun writeSample(sample: ByteArray, timestampUs: Long, key: Boolean) {
        val fmt = currentFormat() ?: return

        if (muxer != null && segmentFormatKey != formatKey) {
            // Parâmetros do vídeo mudaram: fecha o clipe e abre outro.
            finishSegment()
        }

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
            if (!key && !externalMotion && motion.onPFrame(sample.size)) {
                motionFramesInSegment++
            }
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
        try {
            startMuxer(newMuxer, fmt)
        } catch (error: Exception) {
            // Sem isto, um erro aqui (ex.: celular sem espaço) deixava arquivo e muxer abertos.
            runCatching { newMuxer.release() }
            runCatching { part.delete() }
            throw error
        }

        muxer = newMuxer
        segmentFormatKey = formatKey
        partFile = part
        finalFile = target
        segmentStartUs = timestampUs
        segmentStartWallUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        lastPtsUs = -1L
        samplesInSegment = 0
        motionFramesInSegment = 0
        audioFramesInSegment = 0L
        audioOffsetUs = Long.MIN_VALUE
    }

    private fun startMuxer(newMuxer: MediaMuxer, fmt: MediaFormat) {
        track = newMuxer.addTrack(fmt)

        // Só cria a trilha de áudio se o áudio está chegando agora;
        // uma trilha vazia impediria o MP4 de fechar.
        val audioRecent = SystemClock.elapsedRealtime() - lastAudioAtMs < 3_000L
        val aFormat = audioFormat
        audioTrack = if (aFormat != null && audioMode != AudioMode.NONE && audioRecent) {
            newMuxer.addTrack(aFormat)
        } else {
            -1
        }

        if (orientationHint in listOf(90, 180, 270)) {
            newMuxer.setOrientationHint(orientationHint)
        }
        newMuxer.start()
    }

    private fun finishSegment() {
        val activeMuxer = muxer ?: return
        val part = partFile
        val target = finalFile
        val samples = samplesInSegment
        val hasMotion = motionFramesInSegment >= MotionDetector.FRAMES_FOR_MOTION_CLIP

        muxer = null
        partFile = null
        finalFile = null
        samplesInSegment = 0
        audioTrack = -1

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

        val destination = if ((hasMotion || outage) && target != null) {
            File(
                target.parentFile,
                target.name.removeSuffix(".mp4") +
                    (if (outage) DvrKeys.OUTAGE_TAG else "") +
                    (if (hasMotion) DvrKeys.MOTION_SUFFIX else "") +
                    ".mp4"
            )
        } else {
            target
        }

        if (ok && part != null && destination != null && part.renameTo(destination)) {
            onStatus(
                "DVR: clipe ${clock()} pronto ($description)" +
                    if (hasMotion) " • movimento" else ""
            )
        } else {
            runCatching { part?.delete() }
        }
    }

    // ---------- Áudio ----------

    private fun writeAudioFrame(frame: ByteArray) {
        val activeMuxer = muxer ?: return
        if (audioTrack < 0 || frame.isEmpty()) return

        if (audioOffsetUs == Long.MIN_VALUE) {
            val nowUs = SystemClock.elapsedRealtimeNanos() / 1_000L
            audioOffsetUs = (nowUs - segmentStartWallUs).coerceAtLeast(0L)
        }

        val ptsUs = audioOffsetUs +
            audioFramesInSegment * AAC_SAMPLES_PER_FRAME * 1_000_000L / audioSampleRate

        val info = MediaCodec.BufferInfo().apply { set(0, frame.size, ptsUs, 0) }
        activeMuxer.writeSampleData(audioTrack, ByteBuffer.wrap(frame), info)
        audioFramesInSegment++
    }

    private fun feedEncoder(pcm: ByteArray) {
        val encoder = aacEncoder ?: return
        var offset = 0
        var attempts = 0

        while (offset < pcm.size && attempts < 20) {
            drainEncoder()
            val index = encoder.dequeueInputBuffer(5_000L)
            if (index < 0) {
                attempts++
                continue
            }

            val buffer = encoder.getInputBuffer(index) ?: continue
            buffer.clear()
            val count = minOf(buffer.remaining(), pcm.size - offset)
            buffer.put(pcm, offset, count)
            encoder.queueInputBuffer(index, 0, count, encoderPtsUs, 0)

            val samples = count / 2 / audioChannels
            encoderPtsUs += samples * 1_000_000L / audioSampleRate
            offset += count
        }

        drainEncoder()
    }

    private fun drainEncoder() {
        val encoder = aacEncoder ?: return
        while (true) {
            val index = encoder.dequeueOutputBuffer(encoderInfo, 0L)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) return

            val isConfig = (encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
            if (!isConfig && encoderInfo.size > 0) {
                val buffer = encoder.getOutputBuffer(index)
                if (buffer != null) {
                    val frame = ByteArray(encoderInfo.size)
                    buffer.position(encoderInfo.offset)
                    buffer.get(frame, 0, encoderInfo.size)
                    writeAudioFrame(frame)
                }
            }
            encoder.releaseOutputBuffer(index, false)
        }
    }

    private fun releaseEncoder() {
        val encoder = aacEncoder ?: return
        aacEncoder = null
        runCatching { encoder.stop() }
        runCatching { encoder.release() }
    }

    // ---------- Vídeo ----------

    /** Guarda os parâmetros do vídeo e descobre se é H.264 ou H.265. */
    private fun inspectNal(data: ByteArray, start: Int, end: Int) {
        if (end - start < 2) return
        val header = data[start].toInt() and 0xFF

        when ((header shr 1) and 0x3F) {
            32 -> seenVps = START_CODE + data.copyOfRange(start, end)
            33 -> seenHevcSps = START_CODE + data.copyOfRange(start, end)
            34 -> seenHevcPps = START_CODE + data.copyOfRange(start, end)
        }
        when (header and 0x1F) {
            7 -> seenAvcSps = START_CODE + data.copyOfRange(start, end)
            8 -> seenAvcPps = START_CODE + data.copyOfRange(start, end)
        }

        val vps = seenVps
        val hevcSpsSeen = seenHevcSps
        val hevcPpsSeen = seenHevcPps
        if (vps != null && hevcSpsSeen != null && hevcPpsSeen != null) {
            hevcVps = vps
            hevcSps = hevcSpsSeen
            hevcPps = hevcPpsSeen
            codec = VideoCodec.HEVC
            return
        }

        val avcSpsSeen = seenAvcSps
        val avcPpsSeen = seenAvcPps
        if (codec != VideoCodec.HEVC && avcSpsSeen != null && avcPpsSeen != null) {
            avcSps = avcSpsSeen
            avcPps = avcPpsSeen
            codec = VideoCodec.AVC
        }
    }

    /** MediaFormat do codec atual (refeito quando os parâmetros mudam). */
    private fun currentFormat(): MediaFormat? {
        when (codec) {
            VideoCodec.UNKNOWN -> return null

            VideoCodec.HEVC -> {
                val vps = hevcVps ?: return null
                val sps = hevcSps ?: return null
                val pps = hevcPps ?: return null
                val key = "H:${vps.contentHashCode()}:${sps.contentHashCode()}:${pps.contentHashCode()}"
                if (key == formatKey && format != null) return format
                val size = dimensions(sps, true)
                format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_HEVC,
                    size.first,
                    size.second
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(vps + sps + pps))
                }
                formatKey = key
                videoLabel = "H.265 ${size.first}x${size.second}"
            }

            VideoCodec.AVC -> {
                val sps = avcSps ?: return null
                val pps = avcPps ?: return null
                val key = "A:${sps.contentHashCode()}:${pps.contentHashCode()}"
                if (key == formatKey && format != null) return format
                val size = dimensions(sps, false)
                format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC,
                    size.first,
                    size.second
                ).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                }
                formatKey = key
                videoLabel = "H.264 ${size.first}x${size.second}"
            }
        }
        return format
    }

    private fun dimensions(sps: ByteArray, h265: Boolean): Pair<Int, Int> {
        val withCode = runCatching {
            VideoCodecUtils.getWidthHeightFromArray(sps, 0, sps.size, h265)
        }.getOrNull()
        if (withCode != null && withCode.first > 0 && withCode.second > 0) return withCode
        val withoutCode = runCatching {
            VideoCodecUtils.getWidthHeightFromArray(sps, 4, sps.size - 4, h265)
        }.getOrNull()
        if (withoutCode != null && withoutCode.first > 0 && withoutCode.second > 0) return withoutCode
        return Pair(1920, 1080)
    }

    /** Posições [início do cabeçalho, fim] de cada NAL (Annex-B). */
    private fun nalRanges(data: ByteArray, offset: Int, length: Int): List<IntArray> {
        val end = offset + length
        val starts = ArrayList<IntArray>() // [posição do código, tamanho do código]
        var i = offset
        while (i + 3 <= end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 &&
                (data[i + 2].toInt() == 1 ||
                    (i + 4 <= end && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1))
            ) {
                val codeLength = if (data[i + 2].toInt() == 1) 3 else 4
                starts += intArrayOf(i, codeLength)
                i += codeLength
            } else {
                i++
            }
        }

        if (starts.isEmpty()) {
            return listOf(intArrayOf(offset, end))
        }

        val ranges = ArrayList<IntArray>(starts.size)
        for (index in starts.indices) {
            val headerStart = starts[index][0] + starts[index][1]
            val nalEnd = if (index + 1 < starts.size) starts[index + 1][0] else end
            ranges += intArrayOf(headerStart, nalEnd)
        }
        return ranges
    }

    private fun clock(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)
        private const val AAC_SAMPLES_PER_FRAME = 1024L

        private fun withStartCode(nal: ByteArray): ByteArray {
            val hasStart = nal.size >= 4 && nal[0].toInt() == 0 && nal[1].toInt() == 0 &&
                (nal[2].toInt() == 1 || (nal[2].toInt() == 0 && nal[3].toInt() == 1))
            return if (hasStart) nal else START_CODE + nal
        }

        fun makeAacCsd(sampleRate: Int, channels: Int): ByteArray {
            val rates = intArrayOf(
                96_000, 88_200, 64_000, 48_000, 44_100, 32_000,
                24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350
            )
            val rateIndex = rates.indexOf(sampleRate).takeIf { it >= 0 } ?: 11
            val value = (2 shl 11) or (rateIndex shl 7) or (channels.coerceIn(1, 7) shl 3)
            return byteArrayOf((value shr 8).toByte(), (value and 0xFF).toByte())
        }
    }
}

/** Decodificador G.711 (μ-law e A-law) para PCM 16 bits little-endian. */
internal object G711 {
    fun decode(data: ByteArray, offset: Int, length: Int, ulaw: Boolean): ByteArray {
        val pcm = ByteArray(length * 2)
        var out = 0
        for (index in offset until offset + length) {
            val sample = if (ulaw) ulaw(data[index]) else alaw(data[index])
            pcm[out++] = (sample and 0xFF).toByte()
            pcm[out++] = ((sample shr 8) and 0xFF).toByte()
        }
        return pcm
    }

    fun ulaw(value: Byte): Int {
        val u = value.toInt().inv() and 0xFF
        var t = ((u and 0x0F) shl 3) + 0x84
        t = t shl ((u and 0x70) shr 4)
        return if ((u and 0x80) != 0) 0x84 - t else t - 0x84
    }

    fun alaw(value: Byte): Int {
        val a = (value.toInt() and 0xFF) xor 0x55
        var t = (a and 0x0F) shl 4
        val segment = (a and 0x70) shr 4
        when (segment) {
            0 -> t += 8
            1 -> t += 0x108
            else -> {
                t += 0x108
                t = t shl (segment - 1)
            }
        }
        return if ((a and 0x80) != 0) t else -t
    }
}
