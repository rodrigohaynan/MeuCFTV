package com.rodrigohaynan.meucftv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.material3.FilterChip
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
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
                .putExtra(HubService.EXTRA_FROM_UI, true)
        )
    }
}

private val SENSITIVITY_LABELS = listOf("Desligada", "Baixa", "Média", "Alta")

private fun loginErrorMessage(error: Exception): String =
    if (error is ApiException && error.statusCode == 10) {
        "O app ainda não está liberado no Google Cloud (ou o SHA-1 não confere). " +
            "Siga o roteiro de configuração do Google Cloud."
    } else {
        "Falha no login Google (${(error as? ApiException)?.statusCode ?: "?"}): " +
            (error.message ?: error.javaClass.simpleName)
    }

/** Status do DVR (só aparece no celular que grava). */
@Composable
fun DvrStatusCard(hubEnabled: Boolean, cameras: List<SavedCamera> = emptyList()) {
    val context = LocalContext.current
    val cloud = remember { CloudStore(context).load() }

    if (!hubEnabled) {
        RemoteHubStatusCard(cloud = cloud, cameras = cameras)
        return
    }
    if (!cloud.dvrEnabled || !cloud.isConfigured) {
        HubNotRecordingCard(cloud)
        return
    }

    var dvrStatus by remember { mutableStateOf(DvrStatus.summary()) }
    LaunchedEffect(Unit) {
        while (true) {
            dvrStatus = DvrStatus.summary()
            delay(2_000)
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text("● Este celular é o Hub e está gravando", style = MaterialTheme.typography.titleSmall)
            Text(
                if (dvrStatus.isBlank()) "Iniciando..." else dvrStatus,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

/** Hub ligado aqui, mas a gravação na nuvem está desligada: avisa e liga com um toque. */
@Composable
private fun HubNotRecordingCard(initial: CloudConfig) {
    val context = LocalContext.current
    var cloud by remember { mutableStateOf(initial) }
    if (cloud.dvrEnabled && cloud.isConfigured) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                "● Gravação ligada. Os primeiros clipes aparecem em cerca de 1 minuto.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(14.dp)
            )
        }
        return
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("⚠ Este celular é o Hub, mas NÃO está gravando", style = MaterialTheme.typography.titleSmall)
            Text(
                if (!cloud.isConfigured) {
                    "A nuvem não está conectada neste celular. Em Configurações > Nuvem do DVR, " +
                        "conecte o Google Drive ou o Cloudflare R2."
                } else {
                    "\"Gravar neste celular\" está desligado, então nenhum clipe vai para a nuvem. " +
                        "Ligue só no celular que fica em casa (o Hub); no celular que você leva, deixe desligado."
                },
                style = MaterialTheme.typography.bodySmall
            )
            if (cloud.isConfigured) {
                Button(
                    onClick = {
                        val updated = cloud.copy(dvrEnabled = true)
                        CloudStore(context).save(updated)
                        cloud = updated
                        runCatching {
                            context.startService(
                                Intent(context, HubService::class.java)
                                    .setAction(HubService.ACTION_RELOAD_DVR)
                                    .putExtra(HubService.EXTRA_FROM_UI, true)
                            )
                        }
                    }
                ) { Text("Ligar a gravação neste celular") }
            }
        }
    }
}

/**
 * Neste celular o Hub está desligado (ele só assiste). Pergunta ao celular Hub,
 * pela rede, como está a gravação lá e explica o que falta.
 */
@Composable
private fun RemoteHubStatusCard(cloud: CloudConfig, cameras: List<SavedCamera>) {
    val hubs = cameras.filter {
        it.config.rtspPath == PhoneLiveServer.PATH &&
            it.config.host.isNotBlank() &&
            it.config.host != "127.0.0.1" &&
            it.config.password.isNotBlank()
    }

    var title by remember { mutableStateOf("Gravação é feita pelo celular Hub") }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var tips by remember { mutableStateOf<List<String>>(emptyList()) }
    var checking by remember { mutableStateOf(hubs.isNotEmpty()) }

    LaunchedEffect(hubs.map { it.config.host + it.config.password }) {
        if (hubs.isEmpty()) {
            checking = false
            return@LaunchedEffect
        }
        while (true) {
            var answered = false
            val problems = ArrayList<String>()
            for (hub in hubs) {
                val result = withContext(Dispatchers.IO) {
                    HubStatusProbe.fetch(hub.config.host, hub.config.password, hub.config.rtspPort)
                }
                when (result) {
                    is HubStatusProbe.Result.Ok -> {
                        title = "Celular Hub: ${hub.config.name} (${hub.config.host})"
                        lines = result.lines
                        tips = HubStatusProbe.advice(
                            result.lines,
                            if (cloud.isDrive) cloud.driveEmail else "",
                            cameras
                        )
                        answered = true
                    }

                    HubStatusProbe.Result.OldVersion ->
                        problems += "${hub.config.name}: atualize o MeuCFTV nele para ver a situação daqui."

                    HubStatusProbe.Result.WrongPassword ->
                        problems += "${hub.config.name}: senha ao vivo incorreta."

                    is HubStatusProbe.Result.Unreachable ->
                        problems += "${hub.config.name} (${hub.config.host}): não respondeu. " +
                            "Se o IP dele mudou, use Procurar na rede > Atualizar IP."
                }
                if (answered) break
            }
            if (!answered) {
                title = "Não consegui falar com o celular Hub"
                lines = emptyList()
                tips = problems
            }
            checking = false
            delay(30_000)
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            when {
                hubs.isEmpty() -> Text(
                    "Este celular só assiste (Hub desligado aqui). Quem grava é o celular que fica " +
                        "em casa com o Hub ligado. Adicione-o em Configurações > Câmeras > Procurar na rede " +
                        "para ver aqui a situação da gravação dele.",
                    style = MaterialTheme.typography.bodySmall
                )

                checking -> Text("Consultando o celular Hub...", style = MaterialTheme.typography.bodySmall)

                else -> {
                    if (lines.isNotEmpty()) {
                        Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                    }
                    tips.forEach { tip ->
                        Text(
                            "⚠ $tip",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    if (lines.isNotEmpty() && tips.isEmpty()) {
                        Text("Tudo certo no Hub.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun CloudSettingsCard(
    hubEnabled: Boolean,
    onChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    val store = remember { CloudStore(context) }
    val scope = rememberCoroutineScope()

    var cloud by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun applyConfig(updated: CloudConfig, note: String) {
        store.save(updated)
        cloud = store.load()
        editing = false
        message = note
        onChanged()
        if (HubPreferences(context).isEnabled()) {
            reloadDvr(context)
        }
    }

    fun finishDriveLogin() {
        busy = true
        message = "Conectando ao Google Drive..."
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DriveAuth.email(context) }
            }
            busy = false
            result
                .onSuccess { email ->
                    DriveClipStore.clearCache()
                    applyConfig(
                        cloud.copy(provider = CloudConfig.PROVIDER_DRIVE, driveEmail = email),
                        "✓ Conectado ao Google Drive: $email"
                    )
                }
                .onFailure {
                    message = "Falha ao conectar: ${it.message ?: it.javaClass.simpleName}"
                }
        }
    }

    val authLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val authorized = runCatching {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(result.data)
        }
        if (authorized.isSuccess) {
            finishDriveLogin()
        } else {
            busy = false
            val error = authorized.exceptionOrNull()
            message = when {
                error is ApiException && error.statusCode == 16 ->
                    "Login do Google cancelado"
                error is Exception ->
                    loginErrorMessage(error)
                else ->
                    "Login do Google cancelado"
            }
        }
    }

    fun signIn() {
        busy = true
        message = "Abrindo o login do Google..."
        Identity.getAuthorizationClient(context)
            .authorize(DriveAuth.request())
            .addOnSuccessListener { auth ->
                val pending = auth.pendingIntent
                if (auth.hasResolution() && pending != null) {
                    authLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                } else {
                    finishDriveLogin()
                }
            }
            .addOnFailureListener { error ->
                busy = false
                message = loginErrorMessage(error)
            }
    }

    fun signOut() {
        val email = cloud.driveEmail
        busy = true
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { DriveAuth.revoke(context, email) } }
            busy = false
            DriveClipStore.clearCache()
            applyConfig(cloud.copy(driveEmail = ""), "Conta Google desconectada")
        }
    }

    fun testConnection() {
        busy = true
        message = "Testando conexão..."
        val current = cloud
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { ClipStores.create(context, current).describe() }
            }
            busy = false
            message = result.fold(
                onSuccess = { it },
                onFailure = { "Falha: ${it.message ?: it.javaClass.simpleName}" }
            )
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Nuvem do DVR", style = MaterialTheme.typography.titleMedium)
            Text(
                "Onde guardar as gravações das câmeras:",
                style = MaterialTheme.typography.bodySmall
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (cloud.isDrive) {
                    Button(onClick = {}) { Text("Google Drive") }
                    OutlinedButton(
                        onClick = {
                            applyConfig(
                                cloud.copy(provider = CloudConfig.PROVIDER_R2),
                                "Usando Cloudflare R2"
                            )
                        }
                    ) { Text("Cloudflare R2") }
                } else {
                    OutlinedButton(
                        onClick = {
                            applyConfig(
                                cloud.copy(provider = CloudConfig.PROVIDER_DRIVE),
                                "Usando Google Drive"
                            )
                        }
                    ) { Text("Google Drive") }
                    Button(onClick = {}) { Text("Cloudflare R2") }
                }
            }

            if (cloud.isDrive) {
                if (cloud.driveEmail.isBlank()) {
                    Text(
                        "Toque em Entrar com Google e escolha a conta. " +
                            "Use a mesma conta em todos os celulares que vão assistir.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(
                        onClick = { signIn() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Entrar com Google")
                    }
                } else {
                    Text(
                        "✓ Conectado: ${cloud.driveEmail}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { testConnection() }, enabled = !busy) {
                            Text("Testar")
                        }
                        TextButton(onClick = { signOut() }, enabled = !busy) {
                            Text("Sair / trocar conta")
                        }
                    }
                }
                Text(
                    "O app só acessa a pasta MeuCFTV que ele mesmo cria no seu Drive. " +
                        "O espaço grátis (15 GB) é dividido com o Gmail e o Google Fotos.",
                    style = MaterialTheme.typography.bodySmall
                )
            } else {
                Text(
                    if (cloud.r2Configured) {
                        "✓ Cloudflare R2 configurado (bucket ${cloud.bucket})"
                    } else {
                        "Preencha Account ID, Access Key ID, Secret Access Key e bucket " +
                            "em Opções de gravação."
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (cloud.r2Configured) {
                        OutlinedButton(onClick = { testConnection() }, enabled = !busy) {
                            Text("Testar")
                        }
                        OutlinedButton(
                            onClick = {
                                val clipboard =
                                    context.getSystemService(ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("MeuCFTV nuvem", cloud.toShareJson()).apply {
                                        // O Android não mostra a chave na prévia do que foi copiado.
                                        description.extras = android.os.PersistableBundle().apply {
                                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                                        }
                                    }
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
                                // No celular Hub, colar o acesso NÃO desliga a gravação
                                // (antes desligava e o Hub parava de gravar sem avisar).
                                val keepRecording = hubEnabled && cloud.dvrEnabled
                                applyConfig(
                                    parsed.copy(
                                        dvrEnabled = keepRecording,
                                        recordAudio = cloud.recordAudio,
                                        motionSensitivity = cloud.motionSensitivity
                                    ),
                                    if (keepRecording) "Acesso colado • gravação deste Hub continua ligada"
                                    else "Acesso colado • este celular ficou como visualizador"
                                )
                            }
                        }
                    ) {
                        Text("Colar acesso")
                    }
                }
            }

            HorizontalDivider()

            if (editing) {
                CloudSettingsForm(
                    current = cloud,
                    onSave = { applyConfig(it, "Opções salvas") },
                    onCancel = { editing = false }
                )
            } else {
                Text("Gravação", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Gravar neste celular: ${if (cloud.dvrEnabled) "sim" else "não"} • " +
                        "Áudio: ${if (cloud.recordAudio) "sim" else "não"} • " +
                        "Movimento: ${SENSITIVITY_LABELS[cloud.motionSensitivity.coerceIn(0, 3)]} • " +
                        "Limite: ${formatGb(cloud.quotaGb)} GB • Clipes de ${cloud.segmentSeconds}s",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedButton(onClick = { editing = true }) {
                    Text("Opções de gravação")
                }
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }

            if (hubEnabled && cloud.dvrEnabled && !editing) {
                Text(
                    "As mudanças valem na hora para o Hub ligado.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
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
    var recordAudio by remember { mutableStateOf(current.recordAudio) }
    var sensitivity by remember { mutableStateOf(current.motionSensitivity.coerceIn(0, 3)) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!current.isDrive) {
            Text("Cloudflare R2", style = MaterialTheme.typography.titleSmall)

            OutlinedTextField(
                value = accountId,
                onValueChange = { accountId = it },
                label = { Text("Account ID (ou a URL do endpoint)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = accessKeyId,
                onValueChange = { accessKeyId = it },
                label = { Text("Access Key ID (código do token)") },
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

            r2Problems(accountId, accessKeyId, secret, bucket).forEach { problem ->
                Text(
                    "⚠ $problem",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        Text("Gravação", style = MaterialTheme.typography.titleSmall)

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
            label = "Gravar o áudio da câmera",
            checked = recordAudio,
            onChange = { recordAudio = it }
        )

        SwitchRow(
            label = "Stream econômico (imagem SD): menor qualidade, mais horas guardadas",
            checked = subStream,
            onChange = { subStream = it }
        )

        Text(
            "Sensibilidade da detecção de movimento",
            style = MaterialTheme.typography.bodyMedium
        )

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SENSITIVITY_LABELS.forEachIndexed { index, label ->
                if (index == sensitivity) {
                    Button(onClick = { sensitivity = index }) { Text(label) }
                } else {
                    OutlinedButton(onClick = { sensitivity = index }) { Text(label) }
                }
            }
        }

        Text(
            "Ligue \"Gravar\" só no celular de casa. Nos celulares que só assistem, deixe desligado.",
            style = MaterialTheme.typography.bodySmall
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = current.isDrive ||
                    r2Problems(accountId, accessKeyId, secret, bucket).isEmpty(),
                onClick = {
                    onSave(
                        current.copy(
                            accountId = accountId.trim(),
                            accessKeyId = accessKeyId.trim(),
                            secretAccessKey = secret.trim(),
                            bucket = bucket.trim(),
                            quotaGb = quota.replace(',', '.').toDoubleOrNull() ?: 9.0,
                            segmentSeconds = segment.toIntOrNull()?.coerceIn(10, 300) ?: 30,
                            useSubStream = subStream,
                            dvrEnabled = dvrEnabled,
                            recordAudio = recordAudio,
                            motionSensitivity = sensitivity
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
internal fun SwitchRow(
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
    var player: ExoPlayer? = null
}

/** Velocidades do player das gravações. */
private val PLAYBACK_SPEEDS = listOf(0.5f, 1f, 2f, 4f, 8f, 16f)

private fun speedLabel(speed: Float): String =
    if (speed < 1f) "0,5x" else "${speed.toInt()}x"

@OptIn(UnstableApi::class)
private fun ExoPlayer.playSource(context: android.content.Context, playback: PlaybackSource, speed: Float) {
    val http = DefaultHttpDataSource.Factory()
        .setDefaultRequestProperties(playback.headers)
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(30_000)
    val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context, http))
        .createMediaSource(MediaItem.fromUri(playback.url))
    setMediaSource(source)
    prepare()
    applySpeed(speed)
    playWhenReady = true
}

private fun ExoPlayer.applySpeed(speed: Float) {
    setPlaybackSpeed(speed)
    // Acima de 2x o som vira ruído: fica mudo.
    volume = if (speed > 2f) 0f else 1f
}

/** Aba Gravações. */
@Composable
fun RecordingsScreen(
    hubEnabled: Boolean,
    onOpenSettings: () -> Unit,
    preferredCamera: String? = null,
    cameras: List<SavedCamera> = emptyList()
) {
    val context = LocalContext.current
    val cloud = remember { CloudStore(context).load() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // A situação fica no fim da tela; só sobe quando este Hub NÃO está gravando.
        val problem = hubEnabled && (!cloud.dvrEnabled || !cloud.isConfigured)
        if (problem) DvrStatusCard(hubEnabled = true, cameras = cameras)

        if (!cloud.isConfigured) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Nuvem não conectada", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Em Configurações > Nuvem do DVR, toque em Entrar com Google " +
                            "usando a mesma conta do celular de casa.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Button(onClick = onOpenSettings) { Text("Abrir Configurações") }
                }
            }
        } else {
            CloudRecordingsCard(cloud = cloud, preferredCamera = preferredCamera)
        }

        if (!problem) DvrStatusCard(hubEnabled = hubEnabled, cameras = cameras)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun CloudRecordingsCard(
    cloud: CloudConfig,
    preferredCamera: String? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { LocalAwareClipStore(context, ClipStores.create(context, cloud)) }
    val holder = remember { VideoHolder().also { it.player = ExoPlayer.Builder(context).build() } }

    var cameras by remember { mutableStateOf<List<String>>(emptyList()) }
    var camera by remember { mutableStateOf<String?>(null) }
    var dayOffset by remember { mutableStateOf(0) }
    var clips by remember { mutableStateOf<List<ClipRef>>(emptyList()) }
    var hour by remember { mutableStateOf<Int?>(null) }
    var playing by remember { mutableStateOf<ClipRef?>(null) }
    var live by remember { mutableStateOf(false) }
    var motionOnly by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    var refreshTick by remember { mutableStateOf(0) }
    var speed by remember { mutableStateOf(1f) }

    fun visibleClips(): List<ClipRef> =
        if (motionOnly) clips.filter { DvrKeys.isMotion(it.stamp) } else clips

    suspend fun loadClips(slug: String, day: String): List<ClipRef> =
        withContext(Dispatchers.IO) { store.listClips(slug, day) }

    fun play(clip: ClipRef) {
        playing = clip
        scope.launch {
            val source = withContext(Dispatchers.IO) {
                runCatching { store.playback(clip) }
            }
            source
                .onSuccess { playback ->
                    info = "Reproduzindo ${DvrKeys.timeLabel(clip.stamp)}" +
                        (if (DvrKeys.isMotion(clip.stamp)) " • movimento" else "") +
                        (if (DvrKeys.isOutage(clip.stamp)) " • ⚡ falta de energia" else "") +
                        (if (LocalAwareClipStore.isLocal(clip)) " • guardado neste celular, ainda não enviado" else "") +
                        (if (live) " • quase ao vivo" else "")
                    holder.player?.playSource(context, playback, speed)
                }
                .onFailure {
                    info = "Não foi possível abrir o clipe: ${it.message ?: "erro"}"
                }
        }
    }

    fun followLive(after: ClipRef?) {
        scope.launch {
            repeat(60) {
                if (!live) return@launch
                val slug = camera ?: return@launch

                val latest = runCatching { loadClips(slug, dayString(0)) }
                    .getOrDefault(emptyList())
                if (dayOffset == 0 && latest.isNotEmpty()) {
                    clips = latest
                }

                val next = if (after == null) {
                    latest.lastOrNull()
                } else {
                    val newer = latest.filter { it.stamp > after.stamp }
                    // Se ficou muito para trás, pula para o mais recente.
                    if (newer.size > 2) newer.last() else newer.firstOrNull()
                }

                if (next != null) {
                    hour = DvrKeys.hour(next.stamp)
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
        val list = visibleClips()
        val index = list.indexOfFirst { it.id == current.id }
        if (index >= 0 && index + 1 < list.size) {
            val next = list[index + 1]
            hour = DvrKeys.hour(next.stamp)
            play(next)
        } else {
            info = if (motionOnly) "Fim dos clipes com movimento deste dia" else "Fim das gravações deste dia"
        }
    }

    fun runClipAction(label: String, action: (PlaybackSource, String) -> Any?) {
        val clip = playing ?: return
        busy = true
        info = "$label..."
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    action(store.playback(clip), ClipActions.displayName(clip.stamp, clip.camera))
                }
            }
            busy = false
            result
                .onSuccess { value ->
                    if (value is Intent) {
                        info = "Escolha o app para enviar o clipe"
                        runCatching { context.startActivity(value) }
                            .onFailure { info = "Nenhum app para compartilhar" }
                    } else {
                        info = value?.toString() ?: "Pronto"
                    }
                }
                .onFailure {
                    info = "Falha: ${it.message ?: it.javaClass.simpleName}"
                }
        }
    }

    LaunchedEffect(refreshTick) {
        val result = withContext(Dispatchers.IO) {
            runCatching { store.listCameras() }
        }
        result
            .onSuccess { list ->
                // Abre na câmera que estava selecionada no Ao vivo, mesmo sem clipes.
                val preferred = preferredCamera?.takeIf { it.isNotBlank() }
                val all = if (preferred != null && !list.contains(preferred)) list + preferred else list
                cameras = all
                val selected = camera
                if (selected == null || !all.contains(selected)) {
                    camera = preferred ?: all.firstOrNull()
                }
                when {
                    all.isEmpty() -> info = "Ainda não há gravações na nuvem"
                    preferred != null && !list.contains(preferred) ->
                        info = "A câmera $preferred ainda não enviou gravações. " +
                            "No celular de casa, confira o Hub e \"Gravar neste celular\"."
                }
            }
            .onFailure {
                info = if (it is java.net.UnknownHostException || it is java.net.ConnectException) {
                    "Sem internet agora. " + (if (PowerOutage.active) "Os clipes ficam guardados neste celular e " +
                        "sobem para a nuvem quando a internet voltar." else "Tente de novo em instantes.")
                } else {
                    "Falha ao listar câmeras: ${it.message ?: it.javaClass.simpleName}"
                }
            }
    }

    LaunchedEffect(camera, dayOffset, refreshTick) {
        val slug = camera ?: return@LaunchedEffect
        runCatching { loadClips(slug, dayString(dayOffset)) }
            .onSuccess { list ->
                clips = list
                hour = list.lastOrNull()?.let { DvrKeys.hour(it.stamp) }
                if (list.isEmpty()) {
                    info = "Sem clipes em ${dayLabel(dayOffset).lowercase(Locale("pt", "BR"))}"
                }
            }
            .onFailure {
                info = "Falha ao listar clipes: ${it.message ?: it.javaClass.simpleName}"
            }
    }

    DisposableEffect(Unit) {
        val player = holder.player ?: ExoPlayer.Builder(context).build().also { holder.player = it }
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) onClipFinished()
            }

            override fun onPlayerError(error: PlaybackException) {
                val cause = error.cause?.let { c -> c.message?.takeIf { it.isNotBlank() } ?: c.javaClass.simpleName }
                info = "Erro ao reproduzir o clipe (${error.errorCodeName}" + (cause?.let { ": $it" } ?: "") + ")"
                if (live) followLive(playing)
            }
        })
        onDispose {
            holder.player = null
            runCatching { player.release() }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.Black)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = holder.player
                            useController = true
                            controllerShowTimeoutMs = 2_500
                        }
                    },
                    modifier = Modifier.fillMaxSize().clipToBounds()
                )

                if (playing == null) {
                    Text(
                        "Escolha um horário ou toque em Quase ao vivo",
                        color = Color.White,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    camera ?: "Gravações",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    playing?.let { "Clipe ${DvrKeys.timeLabel(it.stamp)}" } ?: "Nenhum clipe aberto",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Button(
                onClick = {
                    live = true
                    motionOnly = false
                    dayOffset = 0
                    followLive(null)
                },
                enabled = camera != null
            ) {
                Text(if (live) "● Ao vivo" else "Quase ao vivo")
            }
        }

        if (playing != null) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Velocidade", style = MaterialTheme.typography.bodySmall)
                PLAYBACK_SPEEDS.forEach { option ->
                    FilterChip(
                        selected = speed == option,
                        onClick = {
                            speed = option
                            holder.player?.applySpeed(option)
                        },
                        label = { Text(speedLabel(option)) }
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        runClipAction("Salvando na galeria") { source, name ->
                            ClipActions.saveToGallery(context, source, name)
                        }
                    }
                ) {
                    Text("Salvar na galeria")
                }

                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        runClipAction("Preparando para compartilhar") { source, name ->
                            ClipActions.prepareShare(context, source, name)
                        }
                    }
                ) {
                    Text("Compartilhar")
                }
            }
        }

        if (info.isNotBlank()) {
            Text(info, style = MaterialTheme.typography.bodySmall)
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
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
                        style = MaterialTheme.typography.titleMedium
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

                val motionCount = clips.count { DvrKeys.isMotion(it.stamp) }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (motionOnly) {
                        Button(onClick = { motionOnly = false }) {
                            Text("● Só movimento ($motionCount)")
                        }
                    } else {
                        OutlinedButton(onClick = { motionOnly = true }) {
                            Text("Só movimento ($motionCount)")
                        }
                    }

                    OutlinedButton(onClick = { refreshTick += 1 }) {
                        Text("Atualizar")
                    }
                }

                val shown = visibleClips()
                val byHour = shown.groupBy { DvrKeys.hour(it.stamp) }

                if (byHour.isEmpty()) {
                    Text(
                        if (motionOnly) "Nenhum movimento neste dia" else "Nenhum clipe neste dia",
                        style = MaterialTheme.typography.bodySmall
                    )
                } else {
                    val selectedHour = hour?.takeIf { byHour.containsKey(it) }
                        ?: byHour.keys.maxOrNull()

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        byHour.keys.sorted().forEach { h ->
                            val moves = byHour[h].orEmpty().count { DvrKeys.isMotion(it.stamp) }
                            val label = String.format(Locale.US, "%02dh", h) +
                                if (moves > 0 && !motionOnly) " •$moves" else ""
                            if (h == selectedHour) {
                                Button(
                                    onClick = { hour = h },
                                    contentPadding = PaddingValues(horizontal = 12.dp)
                                ) { Text(label) }
                            } else {
                                OutlinedButton(
                                    onClick = { hour = h },
                                    contentPadding = PaddingValues(horizontal = 12.dp)
                                ) { Text(label) }
                            }
                        }
                    }

                    val hourClips = selectedHour?.let { byHour[it] }.orEmpty()

                    hourClips.chunked(3).forEach { rowClips ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowClips.forEach { clip ->
                                val isMotion = DvrKeys.isMotion(clip.stamp)
                                val label = (if (LocalAwareClipStore.isLocal(clip)) "📱" else "") +
                                    (if (DvrKeys.isOutage(clip.stamp)) "⚡" else "") +
                                    (if (isMotion) "● " else "") + DvrKeys.timeLabel(clip.stamp)
                                val onClick = {
                                    live = false
                                    play(clip)
                                }
                                val padding = PaddingValues(horizontal = 4.dp)
                                when {
                                    clip.id == playing?.id -> Button(
                                        onClick = onClick,
                                        contentPadding = padding,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(label, maxLines = 1) }

                                    isMotion -> FilledTonalButton(
                                        onClick = onClick,
                                        contentPadding = padding,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(label, maxLines = 1) }

                                    else -> OutlinedButton(
                                        onClick = onClick,
                                        contentPadding = padding,
                                        modifier = Modifier.weight(1f)
                                    ) { Text(label, maxLines = 1) }
                                }
                            }
                            repeat(3 - rowClips.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }

                    Text(
                        "● = movimento  •  ⚡ = falta de energia  •  📱 = ainda neste celular",
                        style = MaterialTheme.typography.bodySmall
                    )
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
        SimpleDateFormat("EEE, dd/MM", Locale("pt", "BR")).format(calendar.time)
    }
}

/** Confere o formato dos dados do Cloudflare R2 antes de salvar. */
private fun r2Problems(
    accountId: String,
    accessKeyId: String,
    secret: String,
    bucket: String
): List<String> {
    val problems = ArrayList<String>()
    val all = listOf(accountId, accessKeyId, secret).map { it.trim() }
    if (all.any { it.startsWith("cfat_") || it.startsWith("cfut_") }) {
        problems += "O \"Valor do token\" (começa com cfat_) não é usado. " +
            "Use o ID da chave de acesso e a chave de acesso secreta."
    }
    val account = R2Client.normalizeAccountId(accountId)
    if (!Regex("^[0-9a-f]{32}$").matches(account)) {
        problems += "Account ID: 32 letras e números (0-9, a-f), " +
            "ou a URL https://<conta>.r2.cloudflarestorage.com."
    }
    if (accessKeyId.trim().length != 32) {
        problems += "Access Key ID: deve ter 32 caracteres (tem ${accessKeyId.trim().length})."
    }
    if (secret.trim().length != 64) {
        problems += "Secret Access Key: deve ter 64 caracteres (tem ${secret.trim().length})."
    }
    if (bucket.isBlank()) {
        problems += "Informe o nome do bucket."
    }
    return problems
}

private fun formatGb(value: Double): String =
    if (value == Math.floor(value)) value.toLong().toString() else value.toString()
