package com.rodrigohaynan.meucftv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------------------
// Ícones desenhados (traço simples, no estilo dos apps de câmera)
// ---------------------------------------------------------------------------

enum class LiveIcon {
    SPEAKER, SPEAKER_OFF, MIC, CAMERA, VIDEO, RECORDING, FULLSCREEN, FULLSCREEN_EXIT,
    CLOUD, JOYSTICK, LIGHT, ARROW_UP, ARROW_DOWN, ARROW_LEFT, ARROW_RIGHT
}

@Composable
fun LineIcon(
    icon: LiveIcon,
    tint: Color,
    size: Dp = 26.dp,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(
            width = w * 0.085f,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        fun p(x: Float, y: Float) = Offset(w * x, h * y)

        fun speakerBody() {
            val body = Path().apply {
                moveTo(w * 0.12f, h * 0.38f)
                lineTo(w * 0.30f, h * 0.38f)
                lineTo(w * 0.50f, h * 0.20f)
                lineTo(w * 0.50f, h * 0.80f)
                lineTo(w * 0.30f, h * 0.62f)
                lineTo(w * 0.12f, h * 0.62f)
                close()
            }
            drawPath(body, tint, style = Fill)
        }

        when (icon) {
            LiveIcon.SPEAKER -> {
                speakerBody()
                drawArc(
                    tint, -50f, 100f, false,
                    topLeft = p(0.46f, 0.34f), size = Size(w * 0.2f, h * 0.32f), style = stroke
                )
                drawArc(
                    tint, -50f, 100f, false,
                    topLeft = p(0.50f, 0.20f), size = Size(w * 0.36f, h * 0.60f), style = stroke
                )
            }

            LiveIcon.SPEAKER_OFF -> {
                speakerBody()
                drawLine(tint, p(0.62f, 0.38f), p(0.86f, 0.62f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.86f, 0.38f), p(0.62f, 0.62f), stroke.width, StrokeCap.Round)
            }

            LiveIcon.MIC -> {
                drawRoundRect(
                    tint, topLeft = p(0.37f, 0.10f), size = Size(w * 0.26f, h * 0.48f),
                    cornerRadius = CornerRadius(w * 0.13f, w * 0.13f), style = Fill
                )
                drawArc(
                    tint, 0f, 180f, false,
                    topLeft = p(0.24f, 0.28f), size = Size(w * 0.52f, h * 0.46f), style = stroke
                )
                drawLine(tint, p(0.5f, 0.74f), p(0.5f, 0.88f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.36f, 0.90f), p(0.64f, 0.90f), stroke.width, StrokeCap.Round)
            }

            LiveIcon.CAMERA -> {
                drawRoundRect(
                    tint, topLeft = p(0.10f, 0.28f), size = Size(w * 0.80f, h * 0.56f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f), style = stroke
                )
                drawLine(tint, p(0.34f, 0.27f), p(0.40f, 0.16f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.40f, 0.16f), p(0.60f, 0.16f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.60f, 0.16f), p(0.66f, 0.27f), stroke.width, StrokeCap.Round)
                drawCircle(tint, radius = w * 0.15f, center = p(0.5f, 0.56f), style = stroke)
            }

            LiveIcon.VIDEO -> {
                drawRoundRect(
                    tint, topLeft = p(0.08f, 0.28f), size = Size(w * 0.58f, h * 0.46f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f), style = stroke
                )
                val lens = Path().apply {
                    moveTo(w * 0.66f, h * 0.46f)
                    lineTo(w * 0.92f, h * 0.30f)
                    lineTo(w * 0.92f, h * 0.72f)
                    lineTo(w * 0.66f, h * 0.56f)
                    close()
                }
                drawPath(lens, tint, style = stroke)
            }

            LiveIcon.RECORDING -> {
                drawCircle(Color(0xFFE53935), radius = w * 0.30f, center = p(0.5f, 0.5f))
                drawCircle(tint, radius = w * 0.42f, center = p(0.5f, 0.5f), style = stroke)
            }

            LiveIcon.FULLSCREEN, LiveIcon.FULLSCREEN_EXIT -> {
                val a = 0.14f
                val b = 0.36f
                val c = 0.64f
                val d = 0.86f
                val corners = if (icon == LiveIcon.FULLSCREEN) {
                    listOf(
                        Triple(p(a, b), p(a, a), p(b, a)),
                        Triple(p(c, a), p(d, a), p(d, b)),
                        Triple(p(d, c), p(d, d), p(c, d)),
                        Triple(p(b, d), p(a, d), p(a, c))
                    )
                } else {
                    listOf(
                        Triple(p(a, b), p(b, b), p(b, a)),
                        Triple(p(c, a), p(c, b), p(d, b)),
                        Triple(p(d, c), p(c, c), p(c, d)),
                        Triple(p(b, d), p(b, c), p(a, c))
                    )
                }
                corners.forEach { (start, corner, end) ->
                    drawLine(tint, start, corner, stroke.width, StrokeCap.Round)
                    drawLine(tint, corner, end, stroke.width, StrokeCap.Round)
                }
            }

            LiveIcon.CLOUD -> {
                drawCircle(tint, radius = w * 0.17f, center = p(0.34f, 0.58f))
                drawCircle(tint, radius = w * 0.22f, center = p(0.54f, 0.46f))
                drawCircle(tint, radius = w * 0.15f, center = p(0.72f, 0.60f))
                drawRoundRect(
                    tint, topLeft = p(0.18f, 0.58f), size = Size(w * 0.68f, h * 0.17f),
                    cornerRadius = CornerRadius(w * 0.08f, w * 0.08f)
                )
            }

            LiveIcon.LIGHT -> {
                // Lâmpada
                drawCircle(tint, radius = w * 0.25f, center = p(0.5f, 0.40f), style = stroke)
                drawLine(tint, p(0.40f, 0.74f), p(0.60f, 0.74f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.44f, 0.86f), p(0.56f, 0.86f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.10f, 0.40f), p(0.16f, 0.40f), stroke.width, StrokeCap.Round)
                drawLine(tint, p(0.84f, 0.40f), p(0.90f, 0.40f), stroke.width, StrokeCap.Round)
            }

            LiveIcon.JOYSTICK -> {
                drawCircle(tint, radius = w * 0.40f, center = p(0.5f, 0.5f), style = stroke)
                listOf(p(0.5f, 0.27f), p(0.5f, 0.73f), p(0.27f, 0.5f), p(0.73f, 0.5f))
                    .forEach { drawCircle(tint, radius = w * 0.07f, center = it) }
            }

            LiveIcon.ARROW_UP, LiveIcon.ARROW_DOWN, LiveIcon.ARROW_LEFT, LiveIcon.ARROW_RIGHT -> {
                val path = Path().apply {
                    when (icon) {
                        LiveIcon.ARROW_UP -> {
                            moveTo(w * 0.5f, h * 0.25f); lineTo(w * 0.78f, h * 0.68f); lineTo(w * 0.22f, h * 0.68f)
                        }
                        LiveIcon.ARROW_DOWN -> {
                            moveTo(w * 0.5f, h * 0.75f); lineTo(w * 0.78f, h * 0.32f); lineTo(w * 0.22f, h * 0.32f)
                        }
                        LiveIcon.ARROW_LEFT -> {
                            moveTo(w * 0.25f, h * 0.5f); lineTo(w * 0.68f, h * 0.22f); lineTo(w * 0.68f, h * 0.78f)
                        }
                        else -> {
                            moveTo(w * 0.75f, h * 0.5f); lineTo(w * 0.32f, h * 0.22f); lineTo(w * 0.32f, h * 0.78f)
                        }
                    }
                    close()
                }
                drawPath(path, tint, style = Fill)
            }
        }
    }
}

/** Traduz erros de conexão RTSP para mensagens curtas em português. */
fun friendlyRtspError(message: String?, config: CameraConfig): String {
    val text = message.orEmpty()
    val isPhone = config.rtspPath == PhoneLiveServer.PATH
    val viaTunnel = config.host == "127.0.0.1" && RemoteAccess.isTunnelPort(config.rtspPort)
    val isLocal = config.host == "127.0.0.1" && !viaTunnel
    return when {
        isPhone && isLocal ->
            "A câmera deste celular não está transmitindo. " +
                "Confira em Configurações > Câmera deste celular."
        text.contains("401") || text.contains("nauthorized", ignoreCase = true) ->
            "Usuário ou senha incorretos."
        viaTunnel && config.rtspPath == PhoneLiveServer.PATH && text.contains("503") ->
            "O Hub responde pela internet, mas a câmera do celular Hub está parada. " +
                "Abra o MeuCFTV nele (ou libere \"Sobrepor a outros apps\" para voltar sozinha)."
        viaTunnel && config.rtspPath == PhoneLiveServer.PATH ->
            "O vídeo do celular Hub não chegou pelo acesso remoto. Toque em Reconectar; se " +
                "continuar, atualize o MeuCFTV também no Hub." +
                (if (text.isNotBlank()) " (detalhe: ${text.take(80)})" else "")
        viaTunnel ->
            "Sem resposta pelo acesso remoto. " + RemoteAccess.status
        RemoteAccess.lastFailure != null && Rtc.isPrivate(config.host.trim()) ->
            "Sem conexão: " + RemoteAccess.lastFailure
        text.contains("ECONNREFUSED") || text.contains("refused", ignoreCase = true) ->
            if (isPhone) "O celular de casa não está transmitindo a câmera." else "A câmera recusou a conexão."
        text.contains("EHOSTUNREACH") || text.contains("ENETUNREACH") ||
            text.contains("unreachable", ignoreCase = true) || text.contains("No route", ignoreCase = true) ->
            "Sem caminho até a câmera. Confira Configurações > Acesso remoto."
        text.contains("timed out", ignoreCase = true) || text.contains("timeout", ignoreCase = true) ||
            text.contains("after ") ->
            "A câmera não respondeu. Ela está ligada e na mesma rede?"
        text.isBlank() -> "Sem sinal da câmera."
        else -> "Sem sinal da câmera."
    }
}

// ---------------------------------------------------------------------------
// Vídeo com controles por cima
// ---------------------------------------------------------------------------

@Composable
private fun OverlayButton(
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun BoxScope.VideoOverlay(
    hdAvailable: Boolean,
    hd: Boolean,
    muted: Boolean,
    recording: Boolean,
    fullscreen: Boolean,
    playing: Boolean = true,
    onToggleHd: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleRecording: () -> Unit,
    onSnapshot: () -> Unit,
    onToggleFullscreen: () -> Unit
) {
    // Selo AO VIVO / REC
    Row(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(10.dp)
            .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(
                    when {
                        recording -> Color(0xFFE53935)
                        playing -> Color(0xFFFF7043)
                        else -> Color(0xFF9E9E9E)
                    },
                    CircleShape
                )
        )
        Text(
            when {
                recording -> "REC"
                playing -> "AO VIVO"
                else -> "CONECTANDO"
            },
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }

    Row(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.65f))
                )
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hdAvailable) {
            OverlayButton(onClick = onToggleHd) {
                Text(
                    if (hd) "FHD" else "SD",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .border(1.5.dp, Color.White, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
        } else {
            Spacer(modifier = Modifier.size(1.dp))
        }

        OverlayButton(onClick = onToggleMute) {
            LineIcon(if (muted) LiveIcon.SPEAKER_OFF else LiveIcon.SPEAKER, Color.White)
        }

        OverlayButton(onClick = onToggleRecording) {
            LineIcon(if (recording) LiveIcon.RECORDING else LiveIcon.VIDEO, Color.White)
        }

        OverlayButton(onClick = onSnapshot) {
            LineIcon(LiveIcon.CAMERA, Color.White)
        }

        OverlayButton(onClick = onToggleFullscreen) {
            LineIcon(
                if (fullscreen) LiveIcon.FULLSCREEN_EXIT else LiveIcon.FULLSCREEN,
                Color.White
            )
        }
    }
}

/** Estado e ações da tela Ao vivo (vêm da MainActivity). */
class LiveActions(
    val onSelectCamera: (SavedCamera) -> Unit,
    val onToggleHd: () -> Unit,
    val onVolumeDown: () -> Unit,
    val onToggleMute: () -> Unit,
    val onVolumeUp: () -> Unit,
    val onToggleRecording: () -> Unit,
    val onSnapshot: () -> Unit,
    val onTalkPress: () -> Unit,
    val onTalkRelease: () -> Unit,
    val onTalkbackCodecChange: (TalkbackCodec) -> Unit,
    val onPtzMove: (Float, Float) -> Unit,
    val onPtzTest: () -> Unit,
    val onOpenRecordings: () -> Unit,
    val onToggleFullscreen: () -> Unit,
    val onMosaicChange: (Boolean) -> Unit = {}
)

class LiveState(
    val cameras: List<SavedCamera>,
    val selectedId: String?,
    val cameraName: String,
    val hdAvailable: Boolean,
    val hd: Boolean,
    val audioDetected: Boolean,
    val muted: Boolean,
    val volumePercent: Int,
    val recording: Boolean,
    val talking: Boolean,
    val talkbackCodec: TalkbackCodec,
    val status: String,
    val isPhoneCamera: Boolean = false,
    val playing: Boolean = true,
    /** Está em SD e o SD desta câmera não tem som (Yoosee). */
    val silentSd: Boolean = false
)

private enum class LivePanel { PTZ, TALK, SOUND, LIGHT }

/** Aba Ao vivo, inspirada no layout do Yoosee. [player] desenha o vídeo. */
@Composable
fun LiveScreen(
    state: LiveState,
    actions: LiveActions,
    player: @Composable (Modifier) -> Unit
) {
    var panel by remember(state.isPhoneCamera) {
        mutableStateOf(if (state.isPhoneCamera) LivePanel.SOUND else LivePanel.PTZ)
    }
    var mosaic by remember { mutableStateOf(false) }

    fun setMosaic(on: Boolean) {
        if (on == mosaic) return
        actions.onMosaicChange(on)
        mosaic = on
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Barra de câmeras (como no Yoosee) + botão do mosaico.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (mosaic) {
                    Pill(
                        text = "Todas as câmeras",
                        selected = true,
                        onClick = {}
                    )
                } else {
                    state.cameras.forEach { camera ->
                        Pill(
                            text = (if (camera.config.rtspPath == PhoneLiveServer.PATH) "📱 " else "") +
                                camera.config.name,
                            selected = camera.id == state.selectedId,
                            onClick = { actions.onSelectCamera(camera) }
                        )
                    }
                }
            }

            Pill(
                text = if (mosaic) "▢ Uma" else "▦ Mosaico",
                selected = false,
                outlined = true,
                onClick = { setMosaic(!mosaic) }
            )
        }

        if (mosaic) {
            MosaicView(
                cameras = state.cameras,
                onOpenCamera = { camera ->
                    setMosaic(false)
                    actions.onSelectCamera(camera)
                },
                onOpenRecordings = actions.onOpenRecordings
            )
            return@Column
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .background(Color.Black)
        ) {
            player(Modifier.fillMaxSize())
            VideoOverlay(
                hdAvailable = state.hdAvailable,
                hd = state.hd,
                muted = state.muted,
                recording = state.recording,
                fullscreen = false,
                playing = state.playing,
                onToggleHd = actions.onToggleHd,
                onToggleMute = actions.onToggleMute,
                onToggleRecording = actions.onToggleRecording,
                onSnapshot = actions.onSnapshot,
                onToggleFullscreen = actions.onToggleFullscreen
            )
        }

        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                state.cameraName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                (when {
                    state.audioDetected -> "Áudio da câmera ativo"
                    state.silentSd -> "Sem som no SD • toque em FHD para ouvir"
                    else -> "Sem áudio da câmera"
                }) +
                    " • volume ${state.volumePercent}%" +
                    (if (state.muted) " (mudo)" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Barra de funções
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            if (!state.isPhoneCamera) {
                FunctionItem("PTZ", LiveIcon.JOYSTICK, panel == LivePanel.PTZ) { panel = LivePanel.PTZ }
                FunctionItem("Interfone", LiveIcon.MIC, panel == LivePanel.TALK) { panel = LivePanel.TALK }
            }
            if (state.isPhoneCamera) {
                FunctionItem("Luz", LiveIcon.LIGHT, panel == LivePanel.LIGHT) { panel = LivePanel.LIGHT }
            }
            FunctionItem("Nuvem", LiveIcon.CLOUD, false) { actions.onOpenRecordings() }
            FunctionItem("Som", LiveIcon.SPEAKER, panel == LivePanel.SOUND) { panel = LivePanel.SOUND }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            when (panel) {
                LivePanel.PTZ -> PtzPad(onMove = actions.onPtzMove, onTest = actions.onPtzTest)
                LivePanel.TALK -> TalkPanel(state, actions)
                LivePanel.SOUND -> SoundPanel(state, actions)
                LivePanel.LIGHT -> state.cameras.firstOrNull { it.id == state.selectedId }
                    ?.let { LightPanel(it.config) }
            }
        }

        if (state.status.isNotBlank()) {
            Text(
                state.status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(16.dp)
                    .fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(10.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

/** Vídeo em tela cheia (horizontal). */
@Composable
fun FullscreenLive(
    state: LiveState,
    actions: LiveActions,
    player: @Composable (Modifier) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        player(Modifier.fillMaxSize())

        Text(
            state.cameraName,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(16.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp)
        )

        VideoOverlay(
            hdAvailable = state.hdAvailable,
            hd = state.hd,
            muted = state.muted,
            recording = state.recording,
            fullscreen = true,
            playing = state.playing,
            onToggleHd = actions.onToggleHd,
            onToggleMute = actions.onToggleMute,
            onToggleRecording = actions.onToggleRecording,
            onSnapshot = actions.onSnapshot,
            onToggleFullscreen = actions.onToggleFullscreen
        )
    }
}

@Composable
private fun Pill(
    text: String,
    selected: Boolean,
    outlined: Boolean = false,
    onClick: () -> Unit
) {
    val background = when {
        selected -> MaterialTheme.colorScheme.primary
        outlined -> Color.Transparent
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val content = if (selected) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    Text(
        text,
        color = content,
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(background)
            .then(
                if (outlined) {
                    Modifier.border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(50))
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    )
}

@Composable
private fun FunctionItem(
    label: String,
    icon: LiveIcon,
    selected: Boolean,
    onClick: () -> Unit
) {
    val color = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .background(
                    if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            LineIcon(icon, color, size = 28.dp)
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = color)
    }
}

@Composable
private fun PtzPad(
    onMove: (Float, Float) -> Unit,
    onTest: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(230.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
        ) {
            val arrowTint = MaterialTheme.colorScheme.onSurfaceVariant

            @Composable
            fun Arrow(icon: LiveIcon, alignment: Alignment, pan: Float, tilt: Float) {
                Box(
                    modifier = Modifier
                        .align(alignment)
                        .padding(8.dp)
                        .size(64.dp)
                        .clip(CircleShape)
                        .clickable { onMove(pan, tilt) },
                    contentAlignment = Alignment.Center
                ) {
                    LineIcon(icon, arrowTint, size = 34.dp)
                }
            }

            Arrow(LiveIcon.ARROW_UP, Alignment.TopCenter, 0f, 0.45f)
            Arrow(LiveIcon.ARROW_DOWN, Alignment.BottomCenter, 0f, -0.45f)
            Arrow(LiveIcon.ARROW_LEFT, Alignment.CenterStart, -0.45f, 0f)
            Arrow(LiveIcon.ARROW_RIGHT, Alignment.CenterEnd, 0.45f, 0f)

            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(84.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape)
            )
        }

        TextButton(onClick = onTest) { Text("Testar ONVIF") }
    }
}

@Composable
private fun TalkPanel(state: LiveState, actions: LiveActions) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(130.dp)
                .background(
                    if (state.talking) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    CircleShape
                )
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            actions.onTalkPress()
                            try {
                                tryAwaitRelease()
                            } finally {
                                actions.onTalkRelease()
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            LineIcon(
                LiveIcon.MIC,
                if (state.talking) {
                    MaterialTheme.colorScheme.onPrimary
                } else {
                    MaterialTheme.colorScheme.onPrimaryContainer
                },
                size = 56.dp
            )
        }

        Text(
            if (state.talking) "Falando... solte para parar" else "Segure para falar",
            style = MaterialTheme.typography.titleSmall
        )

        Text("Codec de fala", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TalkbackCodec.entries.forEach { codec ->
                val label = when (codec) {
                    TalkbackCodec.PCM16 -> "PCM"
                    TalkbackCodec.G711A -> "G711A"
                    TalkbackCodec.G711U -> "G711U"
                }
                if (codec == state.talkbackCodec) {
                    Button(onClick = {}) { Text(label) }
                } else {
                    OutlinedButton(onClick = { actions.onTalkbackCodecChange(codec) }) { Text(label) }
                }
            }
        }
    }
}

@Composable
private fun SoundPanel(state: LiveState, actions: LiveActions) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            when {
                state.audioDetected -> "Áudio da câmera detectado"
                state.silentSd -> "Esta câmera só envia som em FHD"
                else -> "Aguardando áudio da câmera"
            },
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            "${state.volumePercent}%" + if (state.muted) " • mudo" else "",
            style = MaterialTheme.typography.headlineMedium
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = actions.onVolumeDown) { Text("Vol −") }
            Button(onClick = actions.onToggleMute) { Text(if (state.muted) "Ativar som" else "Mudo") }
            OutlinedButton(onClick = actions.onVolumeUp) { Text("Vol +") }
        }
    }
}
