package com.rodrigohaynan.meucftv

import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.background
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
    val liveSlugs = liveCameras.map { cameraSlug(it.config.name) }.toSet()

    LaunchedEffect(cloud) {
        if (!cloud.isConfigured) return@LaunchedEffect
        val list = withContext(Dispatchers.IO) {
            runCatching { ClipStores.create(context, cloud).listCameras() }.getOrDefault(emptyList())
        }
        cloudCameras = list
    }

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

        val columns = if (items.size <= 1) 1 else 2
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
                            modifier = tileModifier
                        )

                        is MosaicItem.Cloud -> MosaicCloudTile(
                            cloud = cloud,
                            slug = item.slug,
                            onClick = onOpenRecordings,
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
            "Toque numa câmera para abrir em tela grande. No mosaico as câmeras ficam sem som.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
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

/** Câmera IP ao vivo, sem áudio, no stream econômico quando disponível. */
@Composable
private fun MosaicLiveTile(
    camera: SavedCamera,
    onClick: () -> Unit,
    modifier: Modifier
) {
    val config = camera.config
    val path = config.rtspPath.trim().trim('/').lowercase()
    val hasSubStream = path == "onvif1" || path == "onvif2"
    // Tenta o stream econômico; se a câmera recusar, usa o principal.
    var useMain by remember(config.host, config.rtspPath) { mutableStateOf(false) }
    val tilePath = if (hasSubStream && !useMain) "/onvif2" else config.rtspPath

    key(config.host, config.rtspPort, tilePath, config.password) {
        var view by remember { mutableStateOf<RtspSurfaceView?>(null) }
        var live by remember { mutableStateOf(false) }
        var state by remember { mutableStateOf("Conectando...") }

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
                            state = friendlyRtspError(message, config)
                        }
                    }
                }

                override fun onRtspFirstFrameRendered() {
                    target.post { live = true }
                }

                override fun onRtspFrameSizeChanged(width: Int, height: Int) = Unit
            })

            val normalizedPath = if (tilePath.startsWith("/")) tilePath else "/$tilePath"
            target.init(
                uri = Uri.parse("rtsp://${config.host}:${config.rtspPort}$normalizedPath"),
                username = config.rtspUser.ifBlank { null },
                password = config.password.ifBlank { null },
                userAgent = "MeuCFTV-mosaico",
                socketTimeout = 7_000
            )
            target.start(
                requestVideo = true,
                requestAudio = false,
                requestApplication = false
            )
        }

        DisposableEffect(Unit) {
            onDispose {
                runCatching { view?.stop() }
            }
        }

        // Se o stream econômico não mostrar imagem em 12 s, tenta o principal.
        LaunchedEffect(Unit) {
            delay(12_000)
            if (!live && hasSubStream && !useMain) useMain = true
        }

        Box(modifier = modifier.clickable(onClick = onClick)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    RtspSurfaceView(ctx).also { rtspView ->
                        view = rtspView
                        start(rtspView)
                    }
                }
            )

            Box(modifier = Modifier.align(Alignment.BottomStart)) {
                TileLabel(config.name, if (live) "● ao vivo" else "")
            }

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
                                .clickable { view?.let { start(it) } }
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
}

/** Câmera só da nuvem (ex.: celular Hub): toca o clipe mais recente e segue. */
@Composable
private fun MosaicCloudTile(
    cloud: CloudConfig,
    slug: String,
    onClick: () -> Unit,
    modifier: Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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

    DisposableEffect(Unit) {
        onDispose { runCatching { holder.view?.stopPlayback() } }
    }

    Box(modifier = modifier.clickable(onClick = onClick)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                VideoView(ctx).apply {
                    setOnPreparedListener { player -> player.setVolume(0f, 0f) }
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

/** Minutos desde o horário do clipe ("20261204-132048"). */
private fun minutesSince(stamp: String): Long =
    runCatching {
        val date = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(stamp.take(15))
        (System.currentTimeMillis() - (date?.time ?: 0L)) / 60_000L
    }.getOrDefault(0L)
