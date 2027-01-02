package com.rodrigohaynan.meucftv

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Botões para trocar de câmera na aba Ao vivo. */
@Composable
fun LiveCameraSelector(
    cameras: List<SavedCamera>,
    selectedId: String?,
    onSelect: (SavedCamera) -> Unit
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        cameras.forEach { camera ->
            if (camera.id == selectedId) {
                Button(onClick = {}) { Text(camera.config.name) }
            } else {
                OutlinedButton(onClick = { onSelect(camera) }) { Text(camera.config.name) }
            }
        }
    }
}

/** Lista de câmeras IP com editar, remover, gravar e busca na rede. */
@Composable
fun CamerasManagerCard(
    cameras: List<SavedCamera>,
    selectedId: String?,
    phoneCamera: PhoneCameraSettings? = null,
    onSave: (SavedCamera) -> Unit,
    onRemove: (SavedCamera) -> Unit,
    onToggleDvr: (SavedCamera) -> Unit,
    onSelect: (SavedCamera) -> Unit,
    isHub: Boolean = true
) {
    var editing by remember { mutableStateOf<SavedCamera?>(null) }
    var quickAdd by remember { mutableStateOf<DiscoveredCamera?>(null) }
    var searching by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }

    val pending = quickAdd
    if (pending != null && editing == null) {
        CameraQuickAdd(
            initialHost = pending.host,
            initialName = pending.name.takeIf { it.isNotBlank() && it != "NVT" && pending.host.isNotBlank() }
                ?: "Câmera ${cameras.size + 1}",
            initialBrand = if (pending.host.isBlank()) CameraBrand.YOOSEE else CameraBrand.guess(pending),
            onvifPort = pending.onvifPort,
            onSave = { config ->
                onSave(SavedCamera(id = "cam-${System.currentTimeMillis()}", config = config))
                quickAdd = null
            },
            onManual = { config ->
                editing = SavedCamera(id = "cam-${System.currentTimeMillis()}", config = config)
                quickAdd = null
            },
            onCancel = { quickAdd = null }
        )
        return
    }

    val current = editing
    if (current != null) {
        val isNew = cameras.none { it.id == current.id }
        CameraSettings(
            current = current.config,
            title = if (isNew) "Nova câmera" else "Editar ${current.config.name}",
            onSave = { config ->
                onSave(current.copy(config = config))
                editing = null
            },
            onCancel = { editing = null }
        )
        return
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Câmeras", style = MaterialTheme.typography.titleMedium)

            if (cameras.isEmpty() && phoneCamera?.enabled != true) {
                Text(
                    "Nenhuma câmera cadastrada. Com o celular no Wi‑Fi das câmeras, " +
                        "toque em Procurar na rede.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            cameras.forEachIndexed { index, camera ->
                if (index > 0) HorizontalDivider()

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        (if (camera.id == selectedId) "● " else "") + camera.config.name,
                        style = MaterialTheme.typography.titleSmall
                    )
                    val isPhoneEntry = camera.config.rtspPath == PhoneLiveServer.PATH
                    Text(
                        "${camera.config.host} • " + when {
                            isPhoneEntry -> "celular (grava a si mesmo)"
                            !isHub -> if (camera.recordInDvr) {
                                "marcada, mas quem grava é o celular Hub"
                            } else {
                                "não grava"
                            }
                            camera.recordInDvr -> "grava no DVR"
                            else -> "não grava no DVR"
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (isPhoneEntry && cameras.any { other ->
                            other.id != camera.id &&
                                other.config.rtspPath == PhoneLiveServer.PATH &&
                                (
                                    isNumberedCopy(other.config.name, camera.config.name) ||
                                        isNumberedCopy(camera.config.name, other.config.name)
                                    )
                        }
                    ) {
                        Text(
                            "Parece repetida (mesmo celular com outro IP). Remova a que não abre.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (camera.id != selectedId) {
                            TextButton(onClick = { onSelect(camera) }) { Text("Ver ao vivo") }
                        }
                        TextButton(onClick = { editing = camera }) { Text("Editar") }
                        if (camera.config.rtspPath != PhoneLiveServer.PATH) {
                            TextButton(onClick = { onToggleDvr(camera) }) {
                                Text(if (camera.recordInDvr) "Não gravar" else "Gravar")
                            }
                        }
                        TextButton(
                            onClick = {
                                if (confirmRemove == camera.id) {
                                    confirmRemove = null
                                    onRemove(camera)
                                } else {
                                    confirmRemove = camera.id
                                }
                            }
                        ) {
                            Text(
                                when {
                                    confirmRemove != camera.id -> "Remover"
                                    camera.id == PhoneCameraSync.LOCAL_ID -> "Confirmar: desligar câmera deste celular"
                                    else -> "Confirmar remoção"
                                }
                            )
                        }
                    }
                }
            }

            if (phoneCamera != null && phoneCamera.enabled) {
                if (cameras.isNotEmpty()) HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "📱 ${phoneCamera.name}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    val context = LocalContext.current
                    val cloudNow = remember(isHub) { CloudStore(context).load() }
                    Text(
                        "Câmera deste celular • " + when {
                            !isHub -> "desligada (ligue o Hub para transmitir)"
                            cloudNow.dvrEnabled && cloudNow.isConfigured -> "ao vivo e grava na nuvem"
                            else -> "só ao vivo (gravação desligada)"
                        } + " • ajuste no cartão abaixo",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { searching = true }) { Text("Procurar na rede") }
                OutlinedButton(
                    onClick = {
                        // Sem busca: escolhe a marca e digita o IP.
                        quickAdd = DiscoveredCamera(host = "", onvifPort = null, rtspOpen = false, name = "", hardware = "")
                    }
                ) {
                    Text("Adicionar manual")
                }
            }
        }
    }

    if (searching) {
        DiscoveryCard(
            existingHosts = cameras.map { "${it.config.host.trim()}:${it.config.rtspPort}" }.toSet(),
            samePhone = { found ->
                cameras.firstOrNull {
                    found.isPhone &&
                        it.config.rtspPath == PhoneLiveServer.PATH &&
                        it.config.host != "127.0.0.1" &&
                        (
                            it.config.name.trim().equals(found.name.trim(), ignoreCase = true) ||
                                isNumberedCopy(it.config.name, found.name)
                            )
                }
            },
            onUpdateHost = { existing, host ->
                onSave(existing.copy(config = existing.config.copy(host = host)))
                searching = false
            },
            onPick = { found ->
                editing = if (found.isPhone) {
                    SavedCamera(
                        id = "cam-${System.currentTimeMillis()}",
                        config = CameraConfig(
                            name = found.name.ifBlank { "Celular" }.take(30),
                            host = found.host,
                            rtspPort = PhoneLiveServer.PORT,
                            onvifPort = PhoneLiveServer.PORT,
                            rtspPath = PhoneLiveServer.PATH,
                            rtspUser = PhoneLiveServer.USER,
                            onvifUser = PhoneLiveServer.USER,
                            password = ""
                        ),
                        recordInDvr = false
                    )
                } else {
                    // Câmera de segurança: tela simples (marca + senha), o resto é automático.
                    quickAdd = found
                    null
                }
                searching = false
            },
            onClose = { searching = false }
        )
    }
}

@Composable
private fun DiscoveryCard(
    existingHosts: Set<String>,
    samePhone: (DiscoveredCamera) -> SavedCamera?,
    onUpdateHost: (SavedCamera, String) -> Unit,
    onPick: (DiscoveredCamera) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf("Procurando câmeras...") }
    var results by remember { mutableStateOf<List<DiscoveredCamera>?>(null) }
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(attempt) {
        results = null
        progress = "Procurando câmeras..."
        val found = withContext(Dispatchers.IO) {
            runCatching {
                CameraDiscovery.scan(context) { message -> progress = message }
            }.getOrElse {
                progress = "Falha na busca: ${it.message ?: it.javaClass.simpleName}"
                emptyList()
            }
        }
        results = found
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Câmeras na rede", style = MaterialTheme.typography.titleMedium)

            val list = results
            when {
                list == null -> {
                    Text(progress, style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                list.isEmpty() -> Text(
                    "Nenhuma câmera encontrada. Confira se este celular está no mesmo Wi‑Fi " +
                        "das câmeras e se elas estão ligadas. Você ainda pode adicionar manualmente.",
                    style = MaterialTheme.typography.bodySmall
                )

                else -> list.forEach { camera ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(camera.title, style = MaterialTheme.typography.titleSmall)
                            val details = buildList {
                                add(camera.host)
                                camera.onvifPort?.let { add("ONVIF $it") }
                                if (camera.rtspOpen) add("RTSP 554")
                                if (camera.hardware.isNotBlank() && camera.hardware != camera.title) {
                                    add(camera.hardware)
                                }
                            }
                            Text(details.joinToString(" • "), style = MaterialTheme.typography.bodySmall)
                        }

                        val port = if (camera.isPhone) PhoneLiveServer.PORT else 554
                        val oldEntry = samePhone(camera)
                        if ("${camera.host}:$port" in existingHosts) {
                            Text("Já cadastrada", style = MaterialTheme.typography.labelMedium)
                        } else if (oldEntry != null) {
                            // Mesmo celular que mudou de IP: atualiza em vez de duplicar.
                            Button(onClick = { onUpdateHost(oldEntry, camera.host) }) { Text("Atualizar IP") }
                        } else {
                            Button(onClick = { onPick(camera) }) { Text("Adicionar") }
                        }
                    }
                }
            }

            if (list != null && list.isNotEmpty()) {
                Text(
                    "Ao adicionar, escolha o app da câmera (Yoosee, iCSee, Intelbras, Tapo...) e digite " +
                        "a senha dela; o MeuCFTV descobre o resto sozinho. Para o celular Hub, use a " +
                        "senha mostrada em \"Câmera deste celular\" nele.",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { attempt += 1 }, enabled = list != null) {
                    Text("Procurar de novo")
                }
                TextButton(onClick = onClose) { Text("Fechar") }
            }
        }
    }
}

/** Configuração do celular Hub como câmera (rascunho + botão Salvar). */
@Composable
fun PhoneCameraCard(
    hubEnabled: Boolean,
    cloudVersion: Int = 0,
    onAddLocal: (PhoneCameraSettings) -> Unit = {},
    onChanged: (PhoneCameraSettings) -> Unit,
    onStartHub: () -> Unit
) {
    val context = LocalContext.current
    val store = remember { PhoneCameraStore(context) }
    var saved by remember { mutableStateOf(store.load()) }
    var draft by remember { mutableStateOf(saved) }
    var message by remember { mutableStateOf("") }
    val cloud = remember(saved, hubEnabled, cloudVersion) { CloudStore(context).load() }

    fun hasCamera() =
        context.checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    fun hasMic() =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun persist() {
        val toSave = draft.copy(name = draft.name.trim().ifBlank { "Celular" })
        store.save(toSave)
        saved = store.load()
        draft = saved
        onChanged(saved)
        message = if (saved.enabled) {
            "✓ Câmera \"${saved.name}\" incluída no DVR"
        } else {
            "Câmera do celular desligada"
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true || hasCamera()) {
            if (draft.recordAudio && result[Manifest.permission.RECORD_AUDIO] == false) {
                draft = draft.copy(recordAudio = false)
            }
            persist()
        } else {
            message = "Sem permissão da câmera o celular não pode gravar"
        }
    }

    fun save() {
        val needsCamera = draft.enabled && !hasCamera()
        val needsMic = draft.enabled && draft.recordAudio && !hasMic()
        if (needsCamera || needsMic) {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        } else {
            persist()
        }
    }

    val changed = draft.copy(name = draft.name.trim()) != saved

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Câmera deste celular", style = MaterialTheme.typography.titleMedium)
            Text(
                "Usa a câmera do próprio celular Hub como mais uma câmera do DVR na nuvem. " +
                    "Deixe-o fixo e no carregador. O Android mostra o aviso de câmera em uso.",
                style = MaterialTheme.typography.bodySmall
            )

            SwitchRow(
                label = "Usar este celular como câmera",
                checked = draft.enabled,
                onChange = { draft = draft.copy(enabled = it) }
            )

            if (draft.enabled) {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { draft = draft.copy(name = it) },
                    label = { Text("Nome da câmera") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                ChoiceRow(
                    label = "Lente",
                    options = listOf("Traseira", "Frontal"),
                    selected = if (draft.useFrontLens) 1 else 0,
                    onSelect = { draft = draft.copy(useFrontLens = it == 1) }
                )

                ChoiceRow(
                    label = "Qualidade",
                    options = listOf("720p", "480p"),
                    selected = if (draft.highQuality) 0 else 1,
                    onSelect = { draft = draft.copy(highQuality = it == 0) }
                )

                ChoiceRow(
                    label = "Girar vídeo",
                    options = listOf("0°", "90°", "180°", "270°"),
                    selected = draft.rotation / 90,
                    onSelect = { draft = draft.copy(rotation = it * 90) }
                )

                SwitchRow(
                    label = "Gravar o som do microfone",
                    checked = draft.recordAudio,
                    onChange = { draft = draft.copy(recordAudio = it) }
                )

                SwitchRow(
                    label = "Clarear a imagem no escuro",
                    checked = draft.nightBoost,
                    onChange = { draft = draft.copy(nightBoost = it) }
                )

                SwitchRow(
                    label = "Acender a lanterna com movimento no escuro",
                    checked = draft.lightOnMotion,
                    onChange = { draft = draft.copy(lightOnMotion = it) }
                )
            }

            Button(
                onClick = { save() },
                enabled = changed,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    when {
                        !changed -> "Salvo"
                        draft.enabled && !saved.enabled -> "Salvar e incluir câmera"
                        else -> "Salvar alterações"
                    }
                )
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }

            if (saved.enabled) {
                HorizontalDivider()
                Text("Para gravar, falta:", style = MaterialTheme.typography.titleSmall)
                CheckLine(cloud.isConfigured, "Nuvem configurada (DVR na nuvem)")
                CheckLine(cloud.dvrEnabled, "\"Gravar neste celular\" ligado no DVR na nuvem")
                CheckLine(hasCamera(), "Permissão da câmera")
                CheckLine(hubEnabled, "Hub ligado")

                if (!hubEnabled) {
                    Button(onClick = onStartHub) {
                        Text(
                            if (cloud.isConfigured && cloud.dvrEnabled) "Ligar Hub agora"
                            else "Ligar Hub (ao vivo, sem gravar)"
                        )
                    }
                }

                if (hubEnabled && cloud.isConfigured && cloud.dvrEnabled) {
                    Text(
                        "Tudo certo: veja o andamento na aba Gravações. Se o celular reiniciar, " +
                            "abra o MeuCFTV uma vez para religar a câmera.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                HorizontalDivider()
                var liveStatus by remember { mutableStateOf("") }
                LaunchedEffect(Unit) {
                    while (true) {
                        liveStatus = if (PhoneLiveServer.isRunning) {
                            "● Transmissão ao vivo ligada • ${PhoneLiveServer.viewers} assistindo"
                        } else if (!hubEnabled) {
                            "Transmissão ao vivo desligada: ligue o Hub"
                        } else {
                            "Transmissão ao vivo desligada: " +
                                DvrStatus.summary().lines()
                                    .firstOrNull { it.contains("(este celular)") }
                                    ?.substringAfter(": ")
                                    .orEmpty()
                                    .ifBlank { "abra o app para ligar a câmera" }
                        }
                        kotlinx.coroutines.delay(2_000)
                    }
                }
                Text(
                    liveStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (PhoneLiveServer.isRunning) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    }
                )
                Text("Ver ao vivo em outros celulares", style = MaterialTheme.typography.titleSmall)
                val addresses = remember(hubEnabled) { HubNetworkInfo.addresses() }
                Text(
                    "No outro celular: Configurações > Câmeras > Procurar na rede (no mesmo Wi‑Fi). " +
                        "Ou adicione manualmente:",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "IP: " + (addresses.joinToString(" ou ") {
                        it.address + if (it.isTailscale) " (Tailscale)" else " (Wi‑Fi)"
                    }.ifBlank { "conecte ao Wi‑Fi" }) +
                        "\nPorta RTSP: ${PhoneLiveServer.PORT} • Caminho: ${PhoneLiveServer.PATH}" +
                        "\nUsuário: ${PhoneLiveServer.USER} • Senha: ${saved.livePassword}",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedButton(
                    onClick = {
                        // A câmera só transmite com o Hub ligado neste celular.
                        if (!hubEnabled) onStartHub()
                        onAddLocal(saved)
                    }
                ) {
                    Text(
                        if (hubEnabled) "Mostrar no Ao vivo deste celular"
                        else "Ligar a câmera e mostrar no Ao vivo"
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckLine(ok: Boolean, label: String) {
    Text(
        (if (ok) "✓  " else "✗  ") + label,
        style = MaterialTheme.typography.bodySmall,
        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    )
}

@Composable
private fun ChoiceRow(
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEachIndexed { index, option ->
                if (index == selected) {
                    Button(onClick = { onSelect(index) }) { Text(option) }
                } else {
                    OutlinedButton(onClick = { onSelect(index) }) { Text(option) }
                }
            }
        }
    }
}

/** true para "Celular Note 12 2" e "Celular Note 12" (o app põe número quando o nome repete). */
internal fun isNumberedCopy(name: String, base: String): Boolean {
    val n = name.trim()
    val b = base.trim()
    if (b.isEmpty() || !n.startsWith("$b ", ignoreCase = true)) return false
    return n.substring(b.length).trim().all { it.isDigit() } && n.length > b.length + 1
}
