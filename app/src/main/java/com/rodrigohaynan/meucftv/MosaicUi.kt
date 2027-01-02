package com.rodrigohaynan.meucftv

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.alexvas.rtsp.widget.RtspStatusListener
import com.alexvas.rtsp.widget.RtspSurfaceView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed class MosaicItem {
    abstract val title: String

    class Live(val camera: SavedCamera) : MosaicItem() {
        override val title: String get() = camera.config.name
    }

    class Cloud(val slug: String) : MosaicItem() {
        override val title: String get() = slug
    }
}

/**
 * Várias câmeras ao mesmo tempo: câmeras IP ao vivo (stream econômico, sem som)
 * e câmeras que só existem na nuvem (ex.: o celular Hub) em "quase ao vivo".
 */
@Composable
fun MosaicView(
    cameras: List<SavedCamera>,
    onOpenCamera: (SavedCamera) -> Unit,
    onOpenRecordings: () -> Unit
) {
    val context = LocalContext.current
    val cloud = remember { CloudStore(context).load() }
    var cloudCameras by remember { mutableStateOf<List<String>>(emptyList()) }

    val liveCameras = cameras.filter { it.config.isConfigured }
    val liveSlugs = liveCameras.map { PhoneCameraSync.cloudFolder(context, it.config) }.toSet()

    LaunchedEffect(cloud) {
        if (!cloud.isConfigured) return@LaunchedEffect
        val list = withContext(Dispatchers.IO) {
            runCatching {
                val store = ClipStores.create(context, cloud)
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                // Só mostra pastas da nuvem que receberam clipe na última hora;
                // pastas antigas (ex.: nome velho de um celular) ficam só em Gravações.
                store.listCameras().filter { slug ->
                    slug !in liveSlugs && runCatching {
                        store.listClips(slug, today).lastOrNull()
                            ?.let { minutesSince(it.stamp) <= HIDE_AFTER_MINUTES } ?: false
                    }.getOrDefault(false)
                }
            }.getOrDefault(emptyList())
        }
        cloudCameras = list
    }

    // Só uma câmera com som por vez no mosaico.
    var audioId by remember { mutableStateOf<String?>(null) }

    val items: List<MosaicItem> =
        liveCameras.map { MosaicItem.Live(it) } +
            cloudCameras.filter { it !in liveSlugs }.map { MosaicItem.Cloud(it) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (items.isEmpty()) {
            Text(
                "Nenhuma câmera para mostrar. Cadastre câmeras em Configurações.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(12.dp)
            )
        }

        val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val columns = mosaicColumns(items.size, landscape)
        items.chunked(columns).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                row.forEach { item ->
                    val tileModifier = Modifier
                        .weight(1f)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black)

                    when (item) {
                        is MosaicItem.Live -> MosaicLiveTile(
                            camera = item.camera,
                            onClick = { onOpenCamera(item.camera) },
                            audioOn = audioId == item.camera.id,
                            onToggleAudio = {
                                audioId = if (audioId == item.camera.id) null else item.camera.id
                            },
                            modifier = tileModifier
                        )

                        is MosaicItem.Cloud -> MosaicCloudTile(
                            cloud = cloud,
                            slug = item.slug,
                            onClick = onOpenRecordings,
                            audioOn = audioId == "cloud:${item.slug}",
                            onToggleAudio = {
                                val id = "cloud:${item.slug}"
                                audioId = if (audioId == id) null else id
                            },
                            modifier = tileModifier
                        )
                    }
                }
                if (row.size < columns) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }

        Text(
            "Toque numa câmera para abrir em tela grande. Use o alto-falante no canto de cada " +
                "câmera para ouvir o som dela (uma por vez).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
}

/** Até 2 câmeras com o celular em pé: uma embaixo da outra, na largura toda da tela. */
internal fun mosaicColumns(cameras: Int, landscape: Boolean): Int = when {
    cameras <= 1 -> 1
    cameras == 2 && !landscape -> 1
    else -> 2
}

@Composable
private fun TileLabel(title: String, detail: String) {
    Row(
        modifier = Modifier
            .padding(6.dp)
            .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        if (detail.isNotBlank()) {
            Text(detail, color = Color.White.copy(alpha = 0.8f), fontSize = 10.sp)
        }
    }
}

/** Botão de som no canto do quadro: só um quadro toca áudio por vez. */
@Composable
private fun TileAudioButton(audioOn: Boolean, onToggle: () -> Unit, modifier: Modifier) {
    Box(
        modifier = modifier
            .padding(6.dp)
            .size(30.dp)
            .clip(CircleShape)
            .background(
                if (audioOn) Color(0xFF1E88E5).copy(alpha = 0.9f) else Color.Black.copy(alpha = 0.55f)
            )
            .clickable(onClick = onToggle),
        contentAlignment = Alignment.Center
    ) {
        LineIcon(if (audioOn) LiveIcon.SPEAKER else LiveIcon.SPEAKER_OFF, Color.White, size = 18.dp)
    }
}

/** Câmera IP ao vivo no stream econômico quando disponível; com som só se escolhida. */
@Composable
private fun MosaicLiveTile(
    camera: SavedCamera,
    onClick: () -> Unit,
    audioOn: Boolean,
    onToggleAudio: () -> Unit,
    modifier: Modifier
) {
    val config = camera.config
    val subStream = config.subStreamPath
    val hasSubStream = subStream != null
    // Tenta o stream econômico; se a câmera recusar, usa o principal.
    var useMain by remember(config.host, config.rtspPath) { mutableStateOf(false) }
    // Com som ligado usa o stream principal: o econômico das Yoosee pode vir sem áudio.
    val tilePath = if (subStream != null && !useMain && !audioOn) subStream else config.mainStreamPath

    val context = LocalContext.current
    var attempt by remember(config.host) { mutableStateOf(0) }
    val retry = remember(config.host, config.password) { RetryState() }
    val visible = rememberAppVisible(onReturn = {
        retry.failures = 0
        attempt += 1
    })
    key(config.host, config.rtspPort, tilePath, config.password, audioOn, attempt) {
        var view by remember { mutableStateOf<RtspSurfaceView?>(null) }
        // Em casa direto; fora de casa pelo acesso remoto.
        var routed by remember { mutableStateOf<CameraConfig?>(null) }
        LaunchedEffect(Unit) {
            routed = withContext(Dispatchers.IO) { RemoteAccess.routeConfig(context, config) }
        }
        var live by remember { mutableStateOf(false) }
        var state by remember { mutableStateOf("Conectando...") }
        var failed by remember { mutableStateOf(false) }

        // Caiu: tenta de novo sozinho, refazendo o caminho (casa ou acesso remoto).
        LaunchedEffect(failed) {
            if (!failed) return@LaunchedEffect
            delay(retry.nextDelayMs(minimum = 5_000L))
            attempt += 1
        }

        fun start(target: RtspSurfaceView) {
            runCatching { target.stop() }
            live = false
            state = "Conectando..."

            target.setStatusListener(object : RtspStatusListener {
                override fun onRtspStatusConnecting() {
                    target.post { state = "Conectando..." }
                }

                override fun onRtspStatusConnected() = Unit

                override fun onRtspStatusFailedUnauthorized() {
                    target.post {
                        live = false
                        state = "Senha inválida"
                    }
                }

                override fun onRtspStatusFailed(message: String?) {
                    target.post {
                        live = false
                        if (hasSubStream && !useMain) {
                            useMain = true
                        } else {
                            state = friendlyRtspError(message, routed ?: config)
                            failed = true
                        }
                    }
                }

                override fun onRtspFirstFrameRendered() {
                    target.post {
                        live = true
                        retry.failures = 0
                    }
                }

                override fun onRtspFrameSizeChanged(width: Int, height: Int) = Unit
            })

            val normalizedPath = if (tilePath.startsWith("/")) tilePath else "/$tilePath"
            val via = routed ?: config
            target.init(
                uri = Uri.parse("rtsp://${via.host}:${via.rtspPort}$normalizedPath"),
                username = config.rtspUser.ifBlank { null },
                password = config.password.ifBlank { null },
                userAgent = "MeuCFTV-mosaico",
                socketTimeout = 7_000
            )
            target.start(
                requestVideo = true,
                requestAudio = audioOn,
                requestApplication = false
            )
        }

        DisposableEffect(Unit) {
            visible.onHidden = { runCatching { view?.stop() } }
            onDispose {
                visible.onHidden = null
                runCatching { view?.stop() }
            }
        }

        // Se o stream econômico não mostrar imagem em 12 s, tenta o principal.
        LaunchedEffect(routed != null) {
            if (routed == null) return@LaunchedEffect
            delay(12_000)
            if (!live && hasSubStream && !useMain) useMain = true
        }

        Box(modifier = modifier.clickable(onClick = onClick)) {
            if (routed != null) {
                AndroidView(
                    // Sem o recorte, no Android 11 ou anterior o vídeo pinta a tela toda de preto.
                    modifier = Modifier.fillMaxSize().clipToBounds(),
                    factory = { ctx ->
                        RtspSurfaceView(ctx).also { rtspView ->
                            view = rtspView
                            rtspView.keepScreenOn = !HubPreferences(ctx).isEnabled()
                            start(rtspView)
                        }
                    }
                )
            }

            Box(modifier = Modifier.align(Alignment.BottomStart)) {
                TileLabel(config.name, if (live) "● ao vivo" else "")
            }

            TileAudioButton(audioOn, onToggleAudio, Modifier.align(Alignment.TopEnd))

            if (!live) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(start = 8.dp, end = 8.dp, bottom = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        state,
                        color = Color.White,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = 3,
                        textAlign = TextAlign.Center
                    )
                    if (state != "Conectando...") {
                        Text(
                            "↻ Tentar de novo",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(top = 4.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color.White.copy(alpha = 0.18f))
                                .clickable {
                                    retry.failures = 0
                                    attempt += 1
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private class TileVideoHolder {
    var view: VideoView? = null
    var player: android.media.MediaPlayer? = null
}

/** Câmera só da nuvem (ex.: celular Hub): toca o clipe mais recente e segue. */
@Composable
private fun MosaicCloudTile(
    cloud: CloudConfig,
    slug: String,
    onClick: () -> Unit,
    audioOn: Boolean,
    onToggleAudio: () -> Unit,
    modifier: Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audioNow by rememberUpdatedState(audioOn)
    val store = remember { ClipStores.create(context, cloud) }
    val holder = remember { TileVideoHolder() }
    var current by remember { mutableStateOf<ClipRef?>(null) }
    var state by remember { mutableStateOf("Carregando...") }
    var stale by remember { mutableStateOf<ClipRef?>(null) }

    fun playNext() {
        scope.launch {
            repeat(60) {
                val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                val clips = withContext(Dispatchers.IO) {
                    runCatching { store.listClips(slug, today) }.getOrDefault(emptyList())
                }
                val playing = current
                val latest = clips.lastOrNull()
                if (playing == null && latest != null && minutesSince(latest.stamp) > STALE_MINUTES) {
                    // Não há gravação nova: mostra quando foi a última em vez de tela preta.
                    stale = latest
                    state = "Sem gravação recente\núltima às ${DvrKeys.timeLabel(latest.stamp).take(5)}"
                    delay(20_000)
                    return@repeat
                }
                stale = null
                val next = if (playing == null) {
                    clips.lastOrNull()
                } else {
                    val newer = clips.filter { it.stamp > playing.stamp }
                    if (newer.size > 2) newer.last() else newer.firstOrNull()
                }

                if (next != null) {
                    val source = withContext(Dispatchers.IO) {
                        runCatching { store.playback(next) }.getOrNull()
                    }
                    if (source != null) {
                        current = next
                        state = ""
                        holder.view?.setVideoURI(Uri.parse(source.url), source.headers)
                        holder.view?.start()
                        return@launch
                    }
                }

                state = if (playing == null) "Sem clipes hoje" else ""
                delay(10_000)
            }
        }
    }

    LaunchedEffect(Unit) { playNext() }

    LaunchedEffect(audioOn) {
        val volume = if (audioOn) 1f else 0f
        runCatching { holder.player?.setVolume(volume, volume) }
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { holder.view?.stopPlayback() } }
    }

    Box(modifier = modifier.clickable(onClick = onClick)) {
        AndroidView(
            // Sem o recorte, no Android 11 ou anterior o vídeo pinta a tela toda de preto.
            modifier = Modifier.fillMaxSize().clipToBounds(),
            factory = { ctx ->
                VideoView(ctx).apply {
                    setOnPreparedListener { player ->
                        holder.player = player
                        val volume = if (audioNow) 1f else 0f
                        player.setVolume(volume, volume)
                    }
                    setOnCompletionListener { playNext() }
                    setOnErrorListener { _, _, _ ->
                        playNext()
                        true
                    }
                    holder.view = this
                }
            }
        )

        Box(modifier = Modifier.align(Alignment.BottomStart)) {
            TileLabel(
                slug,
                (current ?: stale)?.let { "nuvem ${DvrKeys.timeLabel(it.stamp)}" } ?: "nuvem"
            )
        }

        if (state.isBlank()) {
            TileAudioButton(audioOn, onToggleAudio, Modifier.align(Alignment.TopEnd))
        }

        if (state.isNotBlank()) {
            Text(
                state,
                color = Color.White,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 8.dp)
            )
        }
    }
}

private const val STALE_MINUTES = 10
private const val HIDE_AFTER_MINUTES = 60

/** Minutos desde o horário do clipe ("20261204-132048"). */
private fun minutesSince(stamp: String): Long =
    runCatching {
        val date = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(stamp.take(15))
        (System.currentTimeMillis() - (date?.time ?: 0L)) / 60_000L
    }.getOrDefault(0L)
