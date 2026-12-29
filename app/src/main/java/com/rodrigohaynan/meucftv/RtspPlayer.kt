package com.rodrigohaynan.meucftv

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.alexvas.rtsp.widget.RtspDataListener
import com.alexvas.rtsp.widget.RtspStatusListener
import com.alexvas.rtsp.widget.RtspSurfaceView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RtspPlayer(
    config: CameraConfig,
    controller: CameraStreamController,
    onAudioDetected: () -> Unit,
    onStatus: (String) -> Unit,
    modifier: Modifier = Modifier,
    onPlayingChanged: (Boolean) -> Unit = {},
    onRemote: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    var attempt by remember { mutableStateOf(0) }
    // Falhas seguidas: define a espera até tentar de novo sozinho.
    val retry = remember(config.host, config.rtspPath, config.password) { RetryState() }
    // App minimizado: para o vídeo (não gasta dados) e volta quando o app volta.
    val visible = rememberAppVisible(
        keepRunning = { controller.isRecording() },
        onReturn = {
            retry.failures = 0
            attempt += 1
        }
    )
    key(config.host, config.rtspPort, config.rtspPath, config.rtspUser, config.password, attempt) {
        // Em casa conecta direto; fora de casa, pelo acesso remoto (túnel até o Hub).
        var routed by remember { mutableStateOf<CameraConfig?>(null) }
        var waiting by remember { mutableStateOf("Conectando...") }
        var failure by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            onPlayingChanged(false)
            val job = launch {
                while (true) {
                    delay(1_500)
                    waiting = RemoteAccess.status.takeIf { it.endsWith("...") } ?: "Conectando..."
                }
            }
            val result = withContext(Dispatchers.IO) { RemoteAccess.routeConfig(context, config) }
            job.cancel()
            val remote = result != config &&
                (result.host != "127.0.0.1" || RemoteAccess.isTunnelPort(result.rtspPort))
            onRemote(remote)
            val reason = RemoteAccess.lastFailure
            if (!remote && reason != null && Rtc.isPrivate(config.host.trim())) {
                // Nem a rede de casa nem o acesso remoto: mostra o motivo, sem tentar à toa.
                failure = reason
                onStatus("Sem conexão: $reason")
                return@LaunchedEffect
            }
            if (remote) onStatus("Conectado pela internet")
            routed = result
        }

        val target = routed
        val reason = failure
        LaunchedEffect(reason) {
            if (reason == null) return@LaunchedEffect
            delay(retry.nextDelayMs(minimum = 20_000L))
            attempt += 1
        }
        if (target == null) {
            Box(modifier = modifier) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (reason != null) "Sem imagem: $reason" else waiting,
                        color = androidx.compose.ui.graphics.Color.White,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    if (reason != null) {
                        androidx.compose.material3.Button(
                            onClick = { attempt += 1 },
                            modifier = Modifier.padding(top = 12.dp)
                        ) { Text("Tentar de novo") }
                    }
                }
            }
        } else {
            RtspPlayerConnection(
                target, controller, onAudioDetected, onStatus, modifier,
                onPlayingChanged = {
                    if (it) retry.failures = 0
                    onPlayingChanged(it)
                },
                stopSignal = visible,
                retry = retry,
                onRetry = { attempt += 1 }
            )
        }
    }
}

@Composable
private fun RtspPlayerConnection(
    config: CameraConfig,
    controller: CameraStreamController,
    onAudioDetected: () -> Unit,
    onStatus: (String) -> Unit,
    modifier: Modifier,
    onPlayingChanged: (Boolean) -> Unit,
    stopSignal: AppVisibility,
    retry: RetryState,
    onRetry: () -> Unit
) {
    key(
        config.host,
        config.rtspPort,
        config.rtspPath,
        config.rtspUser,
        config.password
    ) {
        var view by remember { mutableStateOf<RtspSurfaceView?>(null) }
        var audioReported by remember { mutableStateOf(false) }
        var playing by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var wrongPassword by remember { mutableStateOf(false) }

        val uri = remember(
            config.host,
            config.rtspPort,
            config.rtspPath
        ) {
            buildRtspUri(config)
        }

        fun startStream(target: RtspSurfaceView) {
            runCatching { target.stop() }

            target.setStatusListener(object : RtspStatusListener {
                override fun onRtspStatusConnecting() {
                    target.post {
                        playing = false
                        failed = false
                        onPlayingChanged(false)
                        onStatus("Conectando vídeo e áudio...")
                    }
                }

                override fun onRtspStatusConnected() {
                    target.post { onStatus("RTSP conectado") }
                }

                override fun onRtspStatusFailedUnauthorized() {
                    target.post {
                        playing = false
                        failed = true
                        wrongPassword = true
                        onPlayingChanged(false)
                        onStatus("Falha RTSP: usuário ou senha inválidos")
                    }
                }

                override fun onRtspStatusFailed(message: String?) {
                    target.post {
                        playing = false
                        failed = true
                        onPlayingChanged(false)
                        onStatus(friendlyRtspError(message, config))
                    }
                }

                override fun onRtspFirstFrameRendered() {
                    target.post {
                        playing = true
                        failed = false
                        onPlayingChanged(true)
                        onStatus("Vídeo ao vivo")
                    }
                }

                override fun onRtspFrameSizeChanged(width: Int, height: Int) {
                    controller.updateFrameSize(width, height)
                }
            })

            target.setDataListener(object : RtspDataListener {
                override fun onRtspDataVideoNalUnitReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    controller.onVideoNalUnit(data, offset, length, timestamp)
                }

                override fun onRtspDataAudioSampleReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    controller.onAudioSample(
                        data,
                        offset,
                        length,
                        timestamp
                    )

                    if (length > 0 && !audioReported) {
                        audioReported = true
                        target.post { onAudioDetected() }
                    }
                }
            })

            target.init(
                uri = uri,
                username = config.rtspUser.ifBlank { null },
                password = config.password.ifBlank { null },
                userAgent = "MeuCFTV",
                socketTimeout = 7_000
            )
            controller.attach(target)
            target.start(
                requestVideo = true,
                requestAudio = true,
                requestApplication = false
            )
        }

        DisposableEffect(Unit) {
            stopSignal.onHidden = { view?.let { current -> runCatching { current.stop() } } }
            onDispose {
                stopSignal.onHidden = null
                view?.let { current ->
                    controller.detach(current)
                    runCatching { current.stop() }
                }
            }
        }

        // Caiu: tenta de novo sozinho, refazendo o caminho (Wi‑Fi de casa ou acesso remoto).
        LaunchedEffect(failed) {
            if (!failed || wrongPassword) return@LaunchedEffect
            delay(retry.nextDelayMs())
            onRetry()
        }

        Box(modifier = modifier) {
            AndroidView(
                // Sem o recorte, no Android 11 ou anterior o vídeo pinta a tela toda de preto.
                modifier = Modifier.fillMaxSize().clipToBounds(),
                factory = { context ->
                    RtspSurfaceView(context).also { rtspView ->
                        view = rtspView
                        // Assistindo, a tela não apaga. No Hub apaga normalmente (fica ligado 24 h).
                        rtspView.keepScreenOn = !HubPreferences(context).isEnabled()
                        startStream(rtspView)
                    }
                }
            )

            // Enquanto conecta mostra só um aviso; o botão aparece se falhar.
            if (!playing && !failed) {
                Text(
                    "Conectando...",
                    color = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            if (failed) {
                FilledTonalButton(
                    onClick = onRetry,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(10.dp)
                ) {
                    Text("▶ Reconectar")
                }
            }
        }
    }
}

private fun buildRtspUri(config: CameraConfig): Uri {
    val path = if (config.rtspPath.startsWith("/")) {
        config.rtspPath
    } else {
        "/${config.rtspPath}"
    }

    return Uri.parse(
        "rtsp://${config.host}:${config.rtspPort}$path"
    )
}

/** Espera crescente entre tentativas automáticas: 3, 6, 12, 24 e no máximo 30 s. */
internal class RetryState {
    var failures = 0

    fun nextDelayMs(minimum: Long = 3_000L): Long {
        val wait = (3_000L shl failures.coerceIn(0, 4)).coerceAtMost(30_000L)
        failures++
        return maxOf(wait, minimum)
    }
}

/** Avisa quando o app sai da tela, para o vídeo parar de gastar dados. */
internal class AppVisibility {
    var onHidden: (() -> Unit)? = null
}

@Composable
internal fun rememberAppVisible(keepRunning: () -> Boolean = { false }, onReturn: () -> Unit): AppVisibility {
    val context = LocalContext.current
    val visibility = remember { AppVisibility() }
    val currentReturn by androidx.compose.runtime.rememberUpdatedState(onReturn)
    val currentKeep by androidx.compose.runtime.rememberUpdatedState(keepRunning)
    DisposableEffect(context) {
        val lifecycle = (context as? androidx.lifecycle.LifecycleOwner)?.lifecycle
        var stopped = false
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> if (!currentKeep()) {
                    stopped = true
                    visibility.onHidden?.invoke()
                }
                androidx.lifecycle.Lifecycle.Event.ON_START -> if (stopped) {
                    stopped = false
                    currentReturn()
                }
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }
    return visibility
}
