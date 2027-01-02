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
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.SystemClock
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

/** Normal; leve para esfriar; leve na falta de energia; pausada (bateria baixa sem energia). */
enum class PhoneCamMode { NORMAL, COOLING, SAVING, PAUSED }

/**
 * Usa a câmera do próprio celular Hub como mais uma câmera do DVR:
 * Camera2 -> codificador H.264 do aparelho -> clipes MP4 (mesmo [SegmentWriter]
 * das câmeras IP) + microfone em AAC. O movimento é visto numa cópia pequena da
 * imagem ([LumaMotionDetector]).
 */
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

    private val saving: Boolean get() = mode == PhoneCamMode.SAVING || mode == PhoneCamMode.COOLING

    /** Cada abertura da câmera tem um número: respostas atrasadas de uma anterior são descartadas. */
    @Volatile private var generation = 0
    private var analyzer: ImageReader? = null
    /** O aparelho não aceitou a segunda imagem (análise de movimento). */
    private var analysisFailed = false
    @Volatile private var lastFrameAt = 0L

    // ---------- Escuro e lanterna (só a thread da câmera mexe) ----------
    private val night = NightLight()
    @Volatile private var lightOnMotion = settings.lightOnMotion
    private var detector: LumaMotionDetector? = null
    private var captureBuilder: CaptureRequest.Builder? = null
    private var captureInfo: CameraCharacteristics? = null
    private var torchOn = false
    private var nightApplied = false
    private var lastLightCheckAt = 0L
    private var exposureKnown = false
    /** Lida por outras threads (resposta aos outros celulares). */
    @Volatile var lightState = PhoneLightState(motion = settings.lightOnMotion)
        private set

    /** Comando vindo deste ou de outro celular. */
    fun commandLight(command: String) {
        when (command) {
            PhoneLightState.MOTION_ON, PhoneLightState.MOTION_OFF -> {
                lightOnMotion = command == PhoneLightState.MOTION_ON
                PhoneCameraStore(context).setLightOnMotion(lightOnMotion)
            }
        }
        handler?.post {
            when (command) {
                PhoneLightState.ON -> night.turnOn(SystemClock.elapsedRealtime())
                PhoneLightState.OFF -> night.turnOff()
            }
            updateLight()
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            captureSession: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val now = SystemClock.elapsedRealtime()
            if (captureSession !== session || now - lastLightCheckAt < 500L) return
            lastLightCheckAt = now
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            exposureKnown = exposure != null && iso != null
            if (!torchOn && exposure != null && iso != null) night.measure(exposure / 1_000_000f, iso)
            updateLight()
        }
    }

    private fun torchAllowed(): Boolean =
        captureInfo?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
            session != null && !DeviceHeat.hot &&
            !(PowerOutage.active && PowerOutage.batteryPct in 0..30)

    /** Aplica lanterna e exposição longa quando algo mudou. */
    private fun updateLight() {
        val allowed = torchAllowed()
        val wantTorch = night.wanted(SystemClock.elapsedRealtime(), lightOnMotion, allowed)
        val wantNight = settings.nightBoost && night.dark && !wantTorch && !saving
        if (wantTorch != torchOn || wantNight != nightApplied) {
            val torchChanged = wantTorch != torchOn
            torchOn = wantTorch
            nightApplied = wantNight
            // A cena muda de brilho de repente: não pode contar como movimento.
            if (torchChanged) detector?.restart()
            applyCapture()
        }
        lightState = PhoneLightState(allowed, torchOn, lightOnMotion, night.dark)
    }

    private fun applyCapture() {
        val builder = captureBuilder ?: return
        val activeSession = session ?: return
        val info = captureInfo ?: return
        runCatching {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchOn) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
            )
            val range = (if (nightApplied) pickNightRange(info) else null) ?: pickFpsRange(info)
            if (range != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            val steps = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
            if (steps != null && step > 0f) {
                // +1 ponto de exposição no escuro.
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    if (nightApplied) (1f / step).toInt().coerceIn(steps.lower, steps.upper) else 0
                )
            }
            activeSession.setRepeatingRequest(builder.build(), captureCallback, handler)
        }.onFailure { onStatus("falha ao ajustar a luz (${describe(it)})") }
    }

    /** Religa se a câmera parar de mandar imagem sem avisar erro. */
    private val stallCheck = object : Runnable {
        override fun run() {
            val activeHandler = handler ?: return
            if (!running.get()) return
            if (!restartPending && encoder != null &&
                SystemClock.elapsedRealtime() - lastFrameAt > STALL_MS
            ) {
                onStatus("câmera parou de mandar imagem; religando")
                scheduleRestart(1_000L)
            }
            activeHandler.postDelayed(this, 10_000L)
        }
    }
    private val restartTask = Runnable {
        restartPending = false
        if (running.get()) openPipeline()
    }

    /** O app voltou para a tela: se a câmera estava parada, tenta de novo já. */
    fun kick() {
        handler?.post {
            if (running.get() && encoder == null && mode != PhoneCamMode.PAUSED) {
                handler?.removeCallbacks(restartTask)
                restartPending = false
                openPipeline()
            }
        }
    }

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
        activeHandler.post {
            // Cancela um religamento pendente: senão abriria a câmera duas vezes.
            activeHandler.removeCallbacks(restartTask)
            restartPending = false
            if (running.get()) openPipeline()
        }
    }

    @Volatile
    private var audioRunning = false
    private var audioThread: Thread? = null
    @Volatile private var lastMicRestartAt = -10 * 60_000L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val newThread = HandlerThread("MeuCFTV-PhoneCam").apply { start() }
        thread = newThread
        val newHandler = Handler(newThread.looper)
        handler = newHandler // antes de abrir: a captura usa este campo
        newHandler.post { openPipeline() }
        newHandler.postDelayed(stallCheck, 10_000L)
    }

    fun stop() {
        running.set(false)
        val activeHandler = handler ?: return
        activeHandler.removeCallbacks(restartTask)
        activeHandler.removeCallbacks(stallCheck)

        val done = CountDownLatch(1)
        activeHandler.post {
            closePipeline()
            done.countDown()
        }
        runCatching { done.await(4, TimeUnit.SECONDS) }

        // Espera um pouco: se a câmera ainda estava abrindo, a resposta dela precisa chegar
        // para ser fechada (senão ficaria presa, com a luz da câmera acesa).
        val oldThread = thread
        activeHandler.postDelayed({ oldThread?.quitSafely() }, 3_000L)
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
        val current = generation
        lastFrameAt = SystemClock.elapsedRealtime()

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
            // Também sem gravar: a lanterna por movimento usa a mesma análise.
            val motionReader = if (!analysisFailed) createAnalyzer(characteristics) else null
            analyzer = motionReader

            val segmentWriter = if (recordClips) {
                SegmentWriter(
                    outbox = outbox,
                    slug = slug,
                    segmentSeconds = cloud.segmentSeconds.coerceIn(10, 300),
                    motionSensitivity = if (saving) cloud.motionSensitivity.coerceAtLeast(2) else cloud.motionSensitivity,
                    orientationHint = settings.rotation,
                    outage = PowerOutage.active,
                    externalMotion = motionReader != null,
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
            encoder = codec // já guardado: se algo falhar abaixo, closePipeline() o libera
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
                        if (current != generation) return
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
            inputSurface = surface
            PhoneLiveServer.requestKeyFrame = {
                handler?.post {
                    if (codec === encoder) {
                        runCatching {
                            codec.setParameters(
                                android.os.Bundle().apply {
                                    putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                                }
                            )
                        }
                    }
                }
            }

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
                        if (current != generation || !running.get()) {
                            runCatching { device.close() }
                            return
                        }
                        camera = device
                        createSession(device, surface, motionReader?.surface, characteristics)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        runCatching { device.close() }
                        if (current != generation) return
                        camera = null
                        onStatus("câmera ocupada por outro app; tentando de novo")
                        scheduleRestart()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        runCatching { device.close() }
                        if (current != generation) return
                        camera = null
                        onStatus("erro ao abrir a câmera ($error); tentando de novo")
                        scheduleRestart()
                    }
                },
                handler
            )

            onStatus("abrindo câmera ${size.width}x${size.height}")
        } catch (error: SecurityException) {
            closePipeline()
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
        analysis: Surface?,
        characteristics: CameraCharacteristics
    ) {
        val current = generation
        try {
            device.createCaptureSession(
                listOfNotNull(surface, analysis),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(captureSession: CameraCaptureSession) {
                        if (!running.get() || current != generation) {
                            runCatching { captureSession.close() }
                            return
                        }
                        session = captureSession
                        try {
                            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                            builder.addTarget(surface)
                            if (analysis != null) builder.addTarget(analysis)
                            builder.set(
                                CaptureRequest.CONTROL_MODE,
                                CameraMetadata.CONTROL_MODE_AUTO
                            )
                            val range = pickFpsRange(characteristics)
                            if (range != null) {
                                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
                            }
                            captureBuilder = builder
                            captureInfo = characteristics
                            applyInitialCapture(captureSession, builder)
                            onStatus(
                                if (mode == PhoneCamMode.COOLING) "celular quente: gravando leve (480p) até esfriar"
                                else if (light) "⚡ falta de energia: gravando leve (480p, 10 quadros/s)"
                                else if (saving) "⚡ falta de energia: gravando"
                                else if (recordClips) "gravando e transmitindo ao vivo"
                                else "transmitindo ao vivo (sem gravar: nuvem não configurada)"
                            )
                        } catch (error: Exception) {
                            if (analysis != null) analysisFailed = true else if (light) lightFailed = true
                            onStatus("falha ao iniciar captura (${describe(error)})")
                            scheduleRestart()
                        }
                    }

                    override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                        if (current != generation) return
                        // Primeiro abre mão da análise de movimento; depois, da imagem leve.
                        val hadAnalysis = analysis != null
                        if (hadAnalysis) analysisFailed = true else if (light) lightFailed = true
                        onStatus("falha ao configurar a câmera; tentando de novo")
                        scheduleRestart(if (hadAnalysis) 1_000L else RESTART_MS)
                    }
                },
                handler
            )
        } catch (error: Exception) {
            if (analysis != null) analysisFailed = true
            onStatus("falha ao configurar a câmera (${describe(error)})")
            scheduleRestart()
        }
    }

    /** Cópia pequena da imagem, só para ver movimento (cerca de 5 vezes por segundo). */
    private fun createAnalyzer(characteristics: CameraCharacteristics): ImageReader? = runCatching {
        val size = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width in 160..720 && it.height in 120..720 }
            ?.minByOrNull { it.width * it.height }
            ?: return@runCatching null
        val motion = LumaMotionDetector(cloud.motionSensitivity.takeIf { it > 0 } ?: 2)
        detector = motion
        val cells = IntArray(LumaMotionDetector.COLUMNS * LumaMotionDetector.ROWS)
        var lastAt = 0L
        ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).apply {
            setOnImageAvailableListener({ reader ->
                runCatching {
                    reader.acquireLatestImage()?.use { image ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastAt < 200L) return@use
                        lastAt = now
                        val plane = image.planes[0]
                        LumaMotionDetector.sample(
                            plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride, cells
                        )
                        if (!exposureKnown && !torchOn) night.measureBrightness(cells.average().toInt())
                        if (motion.onFrame(cells)) {
                            if (cloud.motionSensitivity > 0) writer?.noteMotion()
                            if (lightOnMotion) {
                                night.onMotion(now, torchOn)
                                updateLight()
                            }
                        }
                    }
                }
            }, handler)
        }
    }.getOrNull()

    private fun handleEncoded(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        if (codec !== encoder) return // sobra de uma captura anterior
        lastFrameAt = SystemClock.elapsedRealtime()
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
                if (read < 0) throw IllegalStateException("leitura do microfone falhou ($read)")
                if (read == 0) {
                    Thread.sleep(10)
                    continue
                }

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
            // Tenta recuperar o microfone (no máximo a cada 10 minutos).
            val now = SystemClock.elapsedRealtime()
            if (audioRunning && now - lastMicRestartAt > 10 * 60_000L) {
                lastMicRestartAt = now
                handler?.post { scheduleRestart(1_000L) }
            }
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
        generation++
        PhoneLiveServer.requestKeyFrame = null
        captureBuilder = null
        detector = null
        torchOn = false
        nightApplied = false
        lightState = lightState.copy(available = false, on = false)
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
        runCatching { analyzer?.close() }
        analyzer = null
        runCatching { writer?.close() }
        writer = null
    }

    private fun describe(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() }?.let { "${error.javaClass.simpleName}: $it" }
            ?: error.javaClass.simpleName

    private fun scheduleRestart(delayMs: Long = RESTART_MS) {
        val activeHandler = handler ?: return
        if (!running.get() || restartPending) return
        restartPending = true
        activeHandler.post { if (restartPending) closePipeline() }
        activeHandler.postDelayed(restartTask, delayMs)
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

    /** Faixa que deixa a câmera baixar até ~7-10 quadros/s no escuro, para captar mais luz. */
    private fun pickNightRange(characteristics: CameraCharacteristics): Range<Int>? =
        characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.lower in 5 until FPS && it.upper in FPS..30 }
            ?.minWithOrNull(compareBy({ it.lower }, { it.upper }))

    private fun applyInitialCapture(captureSession: CameraCaptureSession, builder: CaptureRequest.Builder) {
        captureSession.setRepeatingRequest(builder.build(), captureCallback, handler)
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
        private const val RESTART_MS = 10_000L
        private const val STALL_MS = 20_000L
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
