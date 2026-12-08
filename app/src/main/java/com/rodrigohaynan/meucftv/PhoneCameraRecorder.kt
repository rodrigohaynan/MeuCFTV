package com.rodrigohaynan.meucftv

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import com.alexvas.rtsp.RtspClient
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Usa a câmera do próprio celular Hub como mais uma câmera do DVR:
 * Camera2 -> codificador H.264 do aparelho -> clipes MP4 (mesmo [SegmentWriter]
 * das câmeras IP, com movimento) + microfone em AAC.
 */
/** Normal; leve (falta de energia); pausada (bateria baixa na falta de energia). */
enum class PhoneCamMode { NORMAL, SAVING, PAUSED }

class PhoneCameraRecorder(
    private val context: Context,
    private val settings: PhoneCameraSettings,
    private val slug: String,
    private val cloud: CloudConfig,
    private val outbox: File,
    private val recordClips: Boolean = true,
    private val onStatus: (String) -> Unit
) {
    private val running = AtomicBoolean(false)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var writer: SegmentWriter? = null
    private var restartPending = false

    @Volatile
    var mode = PhoneCamMode.NORMAL
        private set

    private val saving: Boolean get() = mode == PhoneCamMode.SAVING

    /** O aparelho recusou a imagem leve: na falta de energia grava na qualidade normal. */
    @Volatile private var lightFailed = false
    private val light: Boolean get() = saving && !lightFailed
    private val fps: Int get() = if (light) SAVING_FPS else FPS

    /** Troca o modo refazendo a captura (mesmo caminho do religamento por erro). */
    fun setMode(newMode: PhoneCamMode) {
        if (newMode == mode) return
        mode = newMode
        lightFailed = false
        val activeHandler = handler ?: return
        // Cancela um religamento pendente: senão abriria a câmera duas vezes.
        activeHandler.removeCallbacksAndMessages(null)
        restartPending = false
        activeHandler.post {
            if (!running.get()) return@post
            openPipeline()
        }
    }

    @Volatile
    private var audioRunning = false
    private var audioThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val newThread = HandlerThread("MeuCFTV-PhoneCam").apply { start() }
        thread = newThread
        handler = Handler(newThread.looper).also { it.post { openPipeline() } }
    }

    fun stop() {
        running.set(false)
        val activeHandler = handler ?: return
        activeHandler.removeCallbacksAndMessages(null)

        val done = CountDownLatch(1)
        activeHandler.post {
            closePipeline()
            done.countDown()
        }
        runCatching { done.await(4, TimeUnit.SECONDS) }

        thread?.quitSafely()
        thread = null
        handler = null
        onStatus("parada")
    }

    private fun hasPermission(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun openPipeline() {
        if (!running.get()) return
        // Nunca abre por cima de uma câmera já aberta (evita prender a câmera).
        closePipeline()

        if (mode == PhoneCamMode.PAUSED) {
            onStatus("pausada: bateria em ${PowerOutage.batteryPct}% na falta de energia (volta com o carregador)")
            return
        }

        if (!hasPermission(Manifest.permission.CAMERA)) {
            onStatus("permita o uso da câmera no app e abra o MeuCFTV")
            return
        }

        try {
            val manager = context.getSystemService(CameraManager::class.java)
                ?: throw IllegalStateException("sem acesso às câmeras")
            val cameraId = pickCamera(manager)
                ?: throw IllegalStateException(
                    "câmera ${if (settings.useFrontLens) "frontal" else "traseira"} não encontrada"
                )
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val size = pickSize(characteristics)

            val segmentWriter = if (recordClips) {
                SegmentWriter(
                    outbox = outbox,
                    slug = slug,
                    segmentSeconds = cloud.segmentSeconds.coerceIn(10, 300),
                    motionSensitivity = if (saving) cloud.motionSensitivity.coerceAtLeast(2) else cloud.motionSensitivity,
                    orientationHint = settings.rotation,
                    outage = PowerOutage.active,
                    // Guarda todos os clipes: descartar não poupa bateria (a câmera grava igual)
                    // e um movimento não detectado faria perder imagem importante.
                    motionOnly = false,
                    onStatus = { onStatus(it.removePrefix("DVR: ")) }
                )
            } else {
                null
            }
            writer = segmentWriter

            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                size.width,
                size.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    when {
                        light -> 350_000
                        settings.highQuality -> 1_500_000
                        else -> 700_000
                    }
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (light && android.os.Build.VERSION.SDK_INT >= 29) {
                    setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                }
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }

            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                    override fun onOutputBufferAvailable(
                        codec: MediaCodec,
                        index: Int,
                        info: MediaCodec.BufferInfo
                    ) {
                        handleEncoded(codec, index, info)
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        if (light) lightFailed = true
                        onStatus("erro no codificador (${describe(e)})")
                        scheduleRestart()
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
                },
                handler
            )
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()
            encoder = codec
            inputSurface = surface

            // O microfone vai para o ao vivo sempre que "Gravar o som" está ligado;
            // nos clipes só entra se a nuvem também estiver com áudio ligado.
            if (settings.recordAudio) {
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    startAudio(segmentWriter?.takeIf { cloud.recordAudio })
                } else {
                    micStatus = "sem permissão do microfone"
                    onStatus("sem permissão do microfone: só vídeo")
                }
            } else {
                micStatus = "desligado em \"Gravar o som do microfone\""
            }

            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        createSession(device, surface, characteristics)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        runCatching { device.close() }
                        camera = null
                        onStatus("câmera ocupada por outro app; tentando de novo")
                        scheduleRestart()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        runCatching { device.close() }
                        camera = null
                        onStatus("erro ao abrir a câmera ($error); tentando de novo")
                        scheduleRestart()
                    }
                },
                handler
            )

            onStatus("abrindo câmera ${size.width}x${size.height}")
        } catch (error: SecurityException) {
            onStatus("o Android bloqueou a câmera; abra o MeuCFTV para liberar")
        } catch (error: Exception) {
            if (light) lightFailed = true
            onStatus("erro (${describe(error)}); tentando de novo")
            scheduleRestart()
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        device: CameraDevice,
        surface: Surface,
        characteristics: CameraCharacteristics
    ) {
        try {
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(captureSession: CameraCaptureSession) {
                        if (!running.get()) {
                            runCatching { captureSession.close() }
                            return
                        }
                        session = captureSession
                        try {
                            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            builder.addTarget(surface)
                            builder.set(
                                CaptureRequest.CONTROL_MODE,
                                CameraMetadata.CONTROL_MODE_AUTO
                            )
                            val range = pickFpsRange(characteristics)
                            if (range != null) {
                                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                            }
                            captureSession.setRepeatingRequest(builder.build(), null, handler)
                            onStatus(
                                if (light) "⚡ falta de energia: gravando leve (480p, 10 quadros/s)"
                                else if (saving) "⚡ falta de energia: gravando"
                                else if (recordClips) "gravando e transmitindo ao vivo"
                                else "transmitindo ao vivo (sem gravar: nuvem não configurada)"
                            )
                        } catch (error: Exception) {
                            if (light) lightFailed = true
                            onStatus("falha ao iniciar captura (${describe(error)})")
                            scheduleRestart()
                        }
                    }

                    override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                        if (light) lightFailed = true
                        onStatus("falha ao configurar a câmera; tentando de novo")
                        scheduleRestart()
                    }
                },
                handler
            )
        } catch (error: Exception) {
            onStatus("falha ao configurar a câmera (${describe(error)})")
            scheduleRestart()
        }
    }

    private fun handleEncoded(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        try {
            val buffer = codec.getOutputBuffer(index)
            val activeWriter = writer
            if (buffer != null && info.size > 0) {
                val data = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(data, 0, info.size)

                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    val (sps, pps) = splitParameterSets(data)
                    if (sps != null && pps != null) {
                        PhoneLiveServer.setParameterSets(sps, pps)
                        val track = RtspClient.VideoTrack()
                        track.videoCodec = RtspClient.VIDEO_CODEC_H264
                        track.sps = sps
                        track.pps = pps
                        activeWriter?.configure(track)
                    }
                } else {
                    activeWriter?.onNalUnit(data, 0, data.size, info.presentationTimeUs)
                    PhoneLiveServer.onFrame(
                        data,
                        info.presentationTimeUs,
                        (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                    )
                }
            }
        } catch (error: Exception) {
            onStatus("erro ao gravar (${error.message ?: "?"})")
        } finally {
            runCatching { codec.releaseOutputBuffer(index, false) }
        }
    }

    // ---------- Microfone ----------

    @SuppressLint("MissingPermission")
    private fun startAudio(segmentWriter: SegmentWriter?) {
        try {
            val minBuffer = AudioRecord.getMinBufferSize(
                AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) return

            val record = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, 8_192)
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                micStatus = "microfone ocupado ou indisponível"
                onStatus("microfone indisponível: gravando só vídeo")
                return
            }

            val aacFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_RATE,
                1
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aac.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aac.start()

            val track = RtspClient.AudioTrack()
            track.audioCodec = RtspClient.AUDIO_CODEC_AAC
            track.sampleRateHz = AUDIO_RATE
            track.channels = 1
            track.config = SegmentWriter.makeAacCsd(AUDIO_RATE, 1)
            segmentWriter?.configureAudio(track, true)
            PhoneLiveServer.setAudioConfig(SegmentWriter.makeAacCsd(AUDIO_RATE, 1), AUDIO_RATE, 1)

            audioRunning = true
            micStatus = "ligado"
            audioThread = Thread(
                { audioLoop(record, aac, segmentWriter) },
                "MeuCFTV-PhoneMic"
            ).apply { start() }
        } catch (error: Exception) {
            micStatus = "falhou (${error.message ?: "?"})"
            onStatus("microfone indisponível (${error.message ?: "?"}): gravando só vídeo")
        }
    }

    private fun audioLoop(record: AudioRecord, aac: MediaCodec, segmentWriter: SegmentWriter?) {
        val pcm = ByteArray(2_048)
        val info = MediaCodec.BufferInfo()
        var ptsUs = 0L

        try {
            record.startRecording()
            while (audioRunning) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) continue

                val inputIndex = aac.dequeueInputBuffer(10_000L)
                if (inputIndex >= 0) {
                    val input = aac.getInputBuffer(inputIndex)
                    if (input != null) {
                        input.clear()
                        val count = minOf(read, input.remaining())
                        input.put(pcm, 0, count)
                        aac.queueInputBuffer(inputIndex, 0, count, ptsUs, 0)
                        ptsUs += (count / 2) * 1_000_000L / AUDIO_RATE
                    }
                }

                while (true) {
                    val outputIndex = aac.dequeueOutputBuffer(info, 0L)
                    if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outputIndex < 0) break

                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (!isConfig && info.size > 0) {
                        val output = aac.getOutputBuffer(outputIndex)
                        if (output != null) {
                            val frame = ByteArray(info.size)
                            output.position(info.offset)
                            output.get(frame, 0, info.size)
                            segmentWriter?.onAudio(frame, 0, frame.size)
                            PhoneLiveServer.onAudio(frame, info.presentationTimeUs)
                        }
                    }
                    aac.releaseOutputBuffer(outputIndex, false)
                }
            }
        } catch (error: Exception) {
            micStatus = "parou (${error.message ?: "?"})"
            onStatus("microfone parou (${error.message ?: "?"})")
        } finally {
            PhoneLiveServer.clearAudio()
            runCatching { record.stop() }
            runCatching { record.release() }
            runCatching { aac.stop() }
            runCatching { aac.release() }
        }
    }

    // ---------- Ciclo de vida ----------

    private fun closePipeline() {
        audioRunning = false
        runCatching { audioThread?.join(1_500) }
        audioThread = null

        runCatching { session?.close() }
        session = null
        runCatching { camera?.close() }
        camera = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { writer?.close() }
        writer = null
    }

    private fun describe(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() }?.let { "${error.javaClass.simpleName}: $it" }
            ?: error.javaClass.simpleName

    private fun scheduleRestart() {
        val activeHandler = handler ?: return
        if (!running.get() || restartPending) return
        restartPending = true
        activeHandler.post { closePipeline() }
        activeHandler.postDelayed(
            {
                restartPending = false
                if (running.get()) openPipeline()
            },
            10_000L
        )
    }

    private fun pickCamera(manager: CameraManager): String? {
        val wanted = if (settings.useFrontLens) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return manager.cameraIdList.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == wanted
            }.getOrDefault(false)
        } ?: manager.cameraIdList.firstOrNull()
    }

    private fun pickSize(characteristics: CameraCharacteristics): Size {
        val targetHeight = if (settings.highQuality && !light) 720 else 480
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes: Array<Size> = map?.getOutputSizes(MediaCodec::class.java)
            ?: map?.getOutputSizes(SurfaceTexture::class.java)
            ?: emptyArray()

        val candidates = sizes.filter {
            it.height <= targetHeight && it.width <= 1920 && it.width % 2 == 0 && it.height % 2 == 0
        }
        val best = candidates.sortedWith(
            compareBy<Size>(
                { if (abs(it.width.toDouble() / it.height - 16.0 / 9.0) < 0.05) 0 else 1 },
                { -(it.width * it.height) }
            )
        ).firstOrNull()

        return best ?: Size(1280, 720)
    }

    private fun pickFpsRange(characteristics: CameraCharacteristics): Range<Int>? {
        val ranges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        val target = fps
        return ranges.firstOrNull { it.lower == target && it.upper == target }
            ?: ranges.filter { it.upper == target }.maxByOrNull { it.lower }
            ?: ranges.filter { it.lower <= target && it.upper >= target }.minByOrNull { it.upper }
    }

    companion object {
        /** Situação do microfone, para mostrar nos outros celulares. */
        @Volatile var micStatus: String = "desligado"

        private const val FPS = 15
        private const val SAVING_FPS = 10
        private const val AUDIO_RATE = 16_000

        /** Separa SPS e PPS do buffer de configuração do codificador. */
        internal fun splitParameterSets(data: ByteArray): Pair<ByteArray?, ByteArray?> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    starts += i
                    i += 3
                } else {
                    i++
                }
            }

            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (index in starts.indices) {
                val payloadStart = starts[index] + 3
                val end = if (index + 1 < starts.size) {
                    // remove o zero extra do código de início de 4 bytes seguinte
                    val next = starts[index + 1]
                    if (next > 0 && data[next - 1].toInt() == 0) next - 1 else next
                } else {
                    data.size
                }
                if (payloadStart >= end) continue
                val nal = byteArrayOf(0, 0, 0, 1) + data.copyOfRange(payloadStart, end)
                when (data[payloadStart].toInt() and 0x1F) {
                    7 -> sps = nal
                    8 -> pps = nal
                }
            }
            return sps to pps
        }
    }
}
