package com.rodrigohaynan.meucftv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.VideoView
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun reloadDvr(context: Context) {
    runCatching {
        context.startService(
            Intent(context, HubService::class.java)
                .setAction(HubService.ACTION_RELOAD_DVR)
        )
    }
}

@Composable
fun CloudDvrSection(
    hubEnabled: Boolean
) {
    val context = LocalContext.current
    val store = remember { CloudStore(context) }
    val scope = rememberCoroutineScope()

    var cloud by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var dvrStatus by remember { mutableStateOf(DvrStatus.summary()) }

    LaunchedEffect(Unit) {
        while (true) {
            dvrStatus = DvrStatus.summary()
            delay(2_000)
        }
    }

    fun applyConfig(updated: CloudConfig, note: String) {
        store.save(updated)
        cloud = store.load()
        editing = false
        message = note
        if (HubPreferences(context).isEnabled()) {
            reloadDvr(context)
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("DVR na nuvem", style = MaterialTheme.typography.titleMedium)

            Text(
                when {
                    !cloud.isConfigured ->
                        "Grava a câmera 24h em clipes curtos e envia ao Cloudflare R2 " +
                            "(grátis até 10 GB). Os outros celulares assistem de qualquer lugar."
                    cloud.dvrEnabled ->
                        "Este celular grava e envia os clipes enquanto o Hub estiver ligado."
                    else ->
                        "Este celular só assiste às gravações (não grava)."
                },
                style = MaterialTheme.typography.bodySmall
            )

            if (cloud.dvrEnabled && hubEnabled && dvrStatus.isNotBlank()) {
                Text(dvrStatus, style = MaterialTheme.typography.bodyMedium)
            }

            if (cloud.dvrEnabled && !hubEnabled) {
                Text(
                    "Ligue o Hub para começar a gravar.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            if (editing) {
                CloudSettingsForm(
                    current = cloud,
                    onSave = { applyConfig(it, "Configuração da nuvem salva") },
                    onCancel = { editing = false }
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editing = true }) {
                        Text(if (cloud.isConfigured) "Configurar" else "Configurar nuvem")
                    }

                    if (cloud.isConfigured) {
                        OutlinedButton(
                            onClick = {
                                message = "Testando conexão..."
                                val current = cloud
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            R2Client(current).list(DvrKeys.ROOT, "/")
                                        }
                                    }
                                    message = result.fold(
                                        onSuccess = {
                                            "Conexão OK • ${it.prefixes.size} câmera(s) com gravações"
                                        },
                                        onFailure = {
                                            "Falha: ${it.message ?: it.javaClass.simpleName}"
                                        }
                                    )
                                }
                            }
                        ) {
                            Text("Testar")
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (cloud.isConfigured) {
                        OutlinedButton(
                            onClick = {
                                val clipboard =
                                    context.getSystemService(ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("MeuCFTV nuvem", cloud.toShareJson())
                                )
                                message =
                                    "Acesso copiado. No outro celular, toque em Colar acesso. " +
                                        "Contém a chave secreta: envie só para você mesmo."
                            }
                        ) {
                            Text("Copiar acesso")
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            val clipboard =
                                context.getSystemService(ClipboardManager::class.java)
                            val text = clipboard?.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                                .orEmpty()
                            val parsed = CloudConfig.fromShareJson(text)
                            if (parsed == null) {
                                message = "Não encontrei um acesso do MeuCFTV copiado"
                            } else {
                                applyConfig(
                                    parsed,
                                    "Acesso colado • este celular ficou como visualizador"
                                )
                            }
                        }
                    ) {
                        Text("Colar acesso")
                    }
                }
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (cloud.isConfigured) {
        key(cloud) {
            CloudRecordingsCard(cloud = cloud)
        }
    }
}

@Composable
private fun CloudSettingsForm(
    current: CloudConfig,
    onSave: (CloudConfig) -> Unit,
    onCancel: () -> Unit
) {
    var accountId by remember { mutableStateOf(current.accountId) }
    var accessKeyId by remember { mutableStateOf(current.accessKeyId) }
    var secret by remember { mutableStateOf(current.secretAccessKey) }
    var bucket by remember { mutableStateOf(current.bucket) }
    var quota by remember { mutableStateOf(formatGb(current.quotaGb)) }
    var segment by remember { mutableStateOf(current.segmentSeconds.toString()) }
    var subStream by remember { mutableStateOf(current.useSubStream) }
    var dvrEnabled by remember { mutableStateOf(current.dvrEnabled) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = accountId,
            onValueChange = { accountId = it },
            label = { Text("Account ID do Cloudflare") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = accessKeyId,
            onValueChange = { accessKeyId = it },
            label = { Text("Access Key ID (token R2)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text("Secret Access Key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = bucket,
            onValueChange = { bucket = it },
            label = { Text("Nome do bucket") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = quota,
                onValueChange = { quota = it },
                label = { Text("Limite (GB)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f)
            )

            OutlinedTextField(
                value = segment,
                onValueChange = { segment = it },
                label = { Text("Clipe (seg)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f)
            )
        }

        SwitchRow(
            label = "Gravar neste celular (o Hub que fica em casa)",
            checked = dvrEnabled,
            onChange = { dvrEnabled = it }
        )

        SwitchRow(
            label = "Stream econômico (/onvif2): menor qualidade, mais horas guardadas",
            checked = subStream,
            onChange = { subStream = it }
        )

        Text(
            "Ligue \"Gravar\" só no celular de casa. Nos celulares que só assistem, deixe desligado.",
            style = MaterialTheme.typography.bodySmall
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onSave(
                        CloudConfig(
                            accountId = accountId.trim(),
                            accessKeyId = accessKeyId.trim(),
                            secretAccessKey = secret.trim(),
                            bucket = bucket.trim(),
                            quotaGb = quota.replace(',', '.').toDoubleOrNull() ?: 9.0,
                            segmentSeconds = segment.toIntOrNull()?.coerceIn(10, 300) ?: 30,
                            useSubStream = subStream,
                            dvrEnabled = dvrEnabled
                        )
                    )
                }
            ) {
                Text("Salvar")
            }

            OutlinedButton(onClick = onCancel) {
                Text("Cancelar")
            }
        }
    }
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium
        )
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private class VideoHolder {
    var view: VideoView? = null
}

@Composable
private fun CloudRecordingsCard(
    cloud: CloudConfig
) {
    val scope = rememberCoroutineScope()
    val client = remember { R2Client(cloud) }
    val holder = remember { VideoHolder() }

    var cameras by remember { mutableStateOf<List<String>>(emptyList()) }
    var camera by remember { mutableStateOf<String?>(null) }
    var dayOffset by remember { mutableStateOf(0) }
    var clips by remember { mutableStateOf<List<String>>(emptyList()) }
    var hour by remember { mutableStateOf<Int?>(null) }
    var playing by remember { mutableStateOf<String?>(null) }
    var live by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }

    suspend fun loadClips(slug: String, day: String): List<String> =
        withContext(Dispatchers.IO) {
            client.list(DvrKeys.dayPrefix(slug, day))
                .objects
                .map { it.key }
                .filter { it.endsWith(".mp4") }
                .sortedBy { DvrKeys.stamp(it) }
        }

    fun play(key: String) {
        playing = key
        scope.launch {
            val url = withContext(Dispatchers.IO) {
                runCatching { client.presignGet(key) }.getOrNull()
            }
            if (url == null) {
                info = "Não foi possível abrir o clipe"
                return@launch
            }
            info = "Reproduzindo ${DvrKeys.timeLabel(key)}" +
                (if (live) " • quase ao vivo" else "")
            holder.view?.setVideoURI(Uri.parse(url))
            holder.view?.start()
        }
    }

    fun followLive(afterKey: String?) {
        scope.launch {
            repeat(60) {
                if (!live) return@launch
                val slug = camera ?: return@launch

                val latest = runCatching { loadClips(slug, dayString(0)) }
                    .getOrDefault(emptyList())
                if (dayOffset == 0 && latest.isNotEmpty()) {
                    clips = latest
                }

                val next = if (afterKey == null) {
                    latest.lastOrNull()
                } else {
                    val newer = latest.filter { DvrKeys.stamp(it) > DvrKeys.stamp(afterKey) }
                    // Se ficou muito para trás, pula para o mais recente.
                    if (newer.size > 2) newer.last() else newer.firstOrNull()
                }

                if (next != null) {
                    hour = DvrKeys.hour(next)
                    play(next)
                    return@launch
                }

                info = "Aguardando o próximo clipe da câmera..."
                delay(5_000)
            }
            info = "Nenhum clipe novo há 5 minutos. O Hub de casa está ligado?"
            live = false
        }
    }

    fun onClipFinished() {
        val current = playing ?: return
        if (live) {
            followLive(current)
            return
        }
        val index = clips.indexOf(current)
        if (index >= 0 && index + 1 < clips.size) {
            val next = clips[index + 1]
            hour = DvrKeys.hour(next)
            play(next)
        } else {
            info = "Fim das gravações deste dia"
        }
    }

    LaunchedEffect(refreshTick) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                client.list(DvrKeys.ROOT, "/")
                    .prefixes
                    .map { it.removePrefix(DvrKeys.ROOT).trim('/') }
                    .filter { it.isNotBlank() }
                    .sorted()
            }
        }
        result
            .onSuccess { list ->
                cameras = list
                val selected = camera
                if (selected == null || !list.contains(selected)) {
                    camera = list.firstOrNull()
                }
                if (list.isEmpty()) {
                    info = "Ainda não há gravações na nuvem"
                }
            }
            .onFailure {
                info = "Falha ao listar câmeras: ${it.message ?: it.javaClass.simpleName}"
            }
    }

    LaunchedEffect(camera, dayOffset, refreshTick) {
        val slug = camera ?: return@LaunchedEffect
        runCatching { loadClips(slug, dayString(dayOffset)) }
            .onSuccess { list ->
                clips = list
                hour = list.lastOrNull()?.let { DvrKeys.hour(it) }
                if (list.isEmpty()) {
                    info = "Sem clipes em ${dayLabel(dayOffset)}"
                }
            }
            .onFailure {
                info = "Falha ao listar clipes: ${it.message ?: it.javaClass.simpleName}"
            }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { holder.view?.stopPlayback() }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Gravações na nuvem", style = MaterialTheme.typography.titleMedium)

            if (cameras.size > 1) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    cameras.forEach { slug ->
                        if (slug == camera) {
                            Button(onClick = {}) { Text(slug) }
                        } else {
                            OutlinedButton(
                                onClick = {
                                    live = false
                                    camera = slug
                                }
                            ) {
                                Text(slug)
                            }
                        }
                    }
                }
            } else if (camera != null) {
                Text("Câmera: $camera", style = MaterialTheme.typography.bodyMedium)
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setOnCompletionListener { onClipFinished() }
                            setOnErrorListener { _, what, extra ->
                                info = "Erro ao reproduzir o clipe ($what/$extra)"
                                if (live) followLive(playing)
                                true
                            }
                            holder.view = this
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (playing == null) {
                    Text(
                        "Escolha um horário abaixo ou toque em Quase ao vivo",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        live = false
                        dayOffset += 1
                    }
                ) {
                    Text("◀")
                }

                Text(
                    dayLabel(dayOffset),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge
                )

                OutlinedButton(
                    onClick = {
                        if (dayOffset > 0) {
                            live = false
                            dayOffset -= 1
                        }
                    },
                    enabled = dayOffset > 0
                ) {
                    Text("▶")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        live = true
                        dayOffset = 0
                        followLive(null)
                    },
                    enabled = camera != null
                ) {
                    Text(if (live) "● Quase ao vivo" else "Quase ao vivo")
                }

                OutlinedButton(onClick = { refreshTick += 1 }) {
                    Text("Atualizar")
                }
            }

            if (info.isNotBlank()) {
                Text(info, style = MaterialTheme.typography.bodySmall)
            }

            val byHour = clips.groupBy { DvrKeys.hour(it) }

            if (byHour.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    byHour.keys.sorted().forEach { h ->
                        val label = String.format(Locale.US, "%02dh", h)
                        if (h == hour) {
                            Button(onClick = { hour = h }) { Text(label) }
                        } else {
                            OutlinedButton(onClick = { hour = h }) { Text(label) }
                        }
                    }
                }

                val hourClips = hour?.let { byHour[it] }.orEmpty()

                hourClips.chunked(3).forEach { rowClips ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        rowClips.forEach { clipKey ->
                            val label = DvrKeys.timeLabel(clipKey)
                            val onClick = {
                                live = false
                                play(clipKey)
                            }
                            if (clipKey == playing) {
                                Button(onClick = onClick, modifier = Modifier.weight(1f)) {
                                    Text(label)
                                }
                            } else {
                                OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f)) {
                                    Text(label)
                                }
                            }
                        }
                        repeat(3 - rowClips.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

private fun dayString(offset: Int): String {
    val calendar = Calendar.getInstance()
    calendar.add(Calendar.DAY_OF_YEAR, -offset)
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(calendar.time)
}

private fun dayLabel(offset: Int): String = when (offset) {
    0 -> "Hoje"
    1 -> "Ontem"
    else -> {
        val calendar = Calendar.getInstance()
        calendar.add(Calendar.DAY_OF_YEAR, -offset)
        SimpleDateFormat("dd/MM/yyyy", Locale.US).format(calendar.time)
    }
}

private fun formatGb(value: Double): String =
    if (value == Math.floor(value)) value.toLong().toString() else value.toString()
