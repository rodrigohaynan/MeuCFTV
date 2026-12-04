package com.rodrigohaynan.meucftv

import android.net.Uri
import androidx.compose.foundation.layout.Box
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
    onPlayingChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    key(config.host, config.rtspPort, config.rtspPath, config.rtspUser, config.password) {
        // Em casa conecta direto; fora de casa, pelo acesso remoto (túnel até o Hub).
        var routed by remember { mutableStateOf<CameraConfig?>(null) }
        var waiting by remember { mutableStateOf("Conectando...") }
        LaunchedEffect(Unit) {
            onPlayingChanged(false)
            val job = launch {
                while (true) {
                    delay(1_500)
                    waiting = "Fora de casa? " + RemoteAccess.status
                }
            }
            val result = withContext(Dispatchers.IO) { RemoteAccess.routeConfig(context, config) }
            job.cancel()
            if (result != config) onStatus("Fora de casa: vídeo pelo acesso remoto")
            routed = result
        }

        val target = routed
        if (target == null) {
            Box(modifier = modifier) {
                Text(
                    waiting,
                    color = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(16.dp)
                )
            }
        } else {
            RtspPlayerConnection(target, controller, onAudioDetected, onStatus, modifier, onPlayingChanged)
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
    onPlayingChanged: (Boolean) -> Unit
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
                userAgent = "MeuCFTV/0.2.0",
                socketTimeout = 7_000
            )
            target.debug = true
            controller.attach(target)
            target.start(
                requestVideo = true,
                requestAudio = true,
                requestApplication = false
            )
        }

        DisposableEffect(Unit) {
            onDispose {
                view?.let { current ->
                    controller.detach(current)
                    runCatching { current.stop() }
                }
            }
        }

        Box(modifier = modifier) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    RtspSurfaceView(context).also { rtspView ->
                        view = rtspView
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
                    onClick = {
                        view?.let { startStream(it) }
                    },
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
