package com.rodrigohaynan.meucftv

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAB_LIVE = 0
private const val TAB_RECORDINGS = 1
private const val TAB_SETTINGS = 2

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        volumeControlStream = AudioManager.STREAM_MUSIC
        RemoteAccess.appContext = applicationContext
        BuildConfigVersion.name = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty()

        HubAliveMonitor.schedule(this)

        setContent {
            MaterialTheme {
                MeuCftvApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        clearHubAlert(this)
        // O Android só deixa ligar a câmera do celular com o app aberto:
        // toda vez que o app volta para a tela, garante que ela está ligada.
        if (HubPreferences(this).isEnabled()) {
            runCatching {
                startService(
                    Intent(this, HubService::class.java)
                        .setAction(HubService.ACTION_ENSURE_PHONE_CAMERA)
                        .putExtra(HubService.EXTRA_FROM_UI, true)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MeuCftvApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val registry = remember { CameraRegistry(context) }
    val store = remember { SecureCameraStore(context) }
    val hubPreferences = remember { HubPreferences(context) }
    val streamController = remember { CameraStreamController() }
    val audioManager = remember {
        context.getSystemService(AudioManager::class.java)
    }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var cameras by remember { mutableStateOf(registry.list()) }
    var selectedCameraId by remember { mutableStateOf(registry.selected()?.id) }
    var config by remember { mutableStateOf(store.load()) }
    var liveHd by remember { mutableStateOf(true) }
    var autoSdApplied by remember { mutableStateOf(false) }
    var cloudVersion by remember { mutableStateOf(0) }
    var phoneCamera by remember { mutableStateOf(PhoneCameraStore(context).load()) }
    var fullscreen by remember { mutableStateOf(false) }
    var tab by remember {
        mutableStateOf(if (config.isConfigured) TAB_LIVE else TAB_SETTINGS)
    }
    var status by remember { mutableStateOf("Pronto") }
    var audioDetected by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var talking by remember { mutableStateOf(false) }
    var hubEnabled by remember {
        mutableStateOf(
            hubPreferences.isEnabled()
        )
    }
    var hubAddresses by remember {
        mutableStateOf(
            HubNetworkInfo.addresses()
        )
    }
    var muted by remember {
        mutableStateOf(audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
    }
    var volumePercent by remember {
        mutableStateOf(getVolumePercent(audioManager))
    }

    val scope = rememberCoroutineScope()

    val onvif = remember(
        config.host,
        config.onvifPort,
        config.onvifUser,
        config.password
    ) {
        OnvifClient(config)
    }

    val talkback = remember(
        config.host,
        config.rtspPort,
        config.rtspPath,
        config.rtspUser,
        config.password,
        config.talkbackCodec
    ) {
        TalkbackClient(config)
    }

    fun startTalkbackIfPermitted() {
        if (
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            status = "Autorize o microfone e depois segure o botão novamente"
            return
        }

        if (talkback.isTalking()) return

        talking = true
        talkback.start(
            onStatus = { message ->
                mainHandler.post {
                    status = message
                }
            },
            onStopped = {
                mainHandler.post {
                    talking = false
                }
            }
        )
    }

    fun stopTalkback() {
        if (talkback.isTalking() || talking) {
            talkback.stop()
            talking = false
            status = "Microfone desligado"
        }
    }

    fun startHub() {
        // Basta ter uma câmera IP cadastrada OU a câmera deste celular ligada.
        if (!config.isConfigured && !PhoneCameraStore(context).load().enabled) {
            status =
                "Cadastre uma câmera ou ligue \"Usar este celular como câmera\" antes de iniciar o Hub"
            return
        }

        runCatching {
            context.startForegroundService(
                Intent(
                    context,
                    HubService::class.java
                ).setAction(
                    HubService.ACTION_START
                ).putExtra(
                    HubService.EXTRA_FROM_UI,
                    true
                )
            )

            hubPreferences.setEnabled(true)
            hubEnabled = true
            HubAliveMonitor.schedule(context)
            hubAddresses =
                HubNetworkInfo.addresses()

            // Sem isso o Android pode fechar o Hub com a tela apagada.
            if (!HubWatchdog.isBatteryExempt(context)) {
                runCatching { context.startActivity(HubWatchdog.batteryExemptionIntent(context)) }
            }

            status =
                "MeuCFTV Hub iniciado"
        }.onFailure {
            status =
                "Falha ao iniciar Hub: " +
                    (it.message ?: "erro desconhecido")
        }
    }

    fun stopHub() {
        runCatching {
            context.startService(
                Intent(
                    context,
                    HubService::class.java
                ).setAction(
                    HubService.ACTION_STOP
                )
            )
        }

        hubPreferences.setEnabled(false)
        hubEnabled = false
        HubAliveMonitor.schedule(context)
        status = "MeuCFTV Hub desligado"
    }

    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        status = if (granted) {
            "Microfone autorizado • segure o botão para falar"
        } else {
            "Permissão do microfone negada"
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            talkback.stop()
            if (streamController.isRecording()) {
                streamController.stopRecording { }
            }
        }
    }

    fun reloadHubDvr() {
        if (!hubPreferences.isEnabled()) return
        runCatching {
            context.startService(
                Intent(context, HubService::class.java)
                    .setAction(HubService.ACTION_RELOAD_DVR)
                    .putExtra(HubService.EXTRA_FROM_UI, true)
            )
        }
    }

    fun refreshCameras() {
        cameras = registry.list()
        selectedCameraId = registry.selected()?.id
        config = store.load()
    }

    fun stopLiveActivity() {
        if (streamController.isRecording()) {
            streamController.stopRecording { message ->
                mainHandler.post { status = message }
            }
            recording = false
        }
        stopTalkback()
    }

    fun selectCamera(camera: SavedCamera) {
        if (camera.id == selectedCameraId) return
        stopLiveActivity()
        registry.select(camera.id)
        refreshCameras()
        audioDetected = false
        status = "Câmera: ${camera.config.name}"
    }

    // Conta: traz as câmeras da conta e aprende o IP de internet das redes delas.
    LaunchedEffect(tab) {
        val synced = withContext(Dispatchers.IO) {
            runCatching {
                val ok = AccountSync.syncNow(context, force = false)
                AccountSync.learnPublicIps(context)
                ok
            }.getOrDefault(false)
        }
        if (synced) refreshCameras()
    }

    // Câmera do celular Hub ao vivo: entra sozinha na lista de câmeras.
    LaunchedEffect(cloudVersion, phoneCamera, hubEnabled, tab) {
        val changed = withContext(Dispatchers.IO) {
            runCatching { PhoneCameraSync.sync(context, registry) }.getOrDefault(false)
        }
        if (changed) refreshCameras()
    }

    // Android 13+: sem esta permissão os avisos do Hub ("toque para religar",
    // "Hub fora do ar") nunca aparecem.
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(hubEnabled, cameras.isNotEmpty()) {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            (hubEnabled || cameras.isNotEmpty()) &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    // Depois de reiniciar o celular, o Android só deixa religar a câmera
    // do celular Hub com o app aberto.
    LaunchedEffect(Unit) {
        if (
            hubPreferences.isEnabled() &&
            PhoneCameraStore(context).load().enabled
        ) {
            runCatching {
                context.startService(
                    Intent(context, HubService::class.java)
                        .setAction(HubService.ACTION_ENSURE_PHONE_CAMERA)
                        .putExtra(HubService.EXTRA_FROM_UI, true)
                )
            }
        }
    }

    fun selectTab(newTab: Int) {
        if (newTab != TAB_LIVE) {
            if (streamController.isRecording()) {
                streamController.stopRecording { message ->
                    mainHandler.post { status = message }
                }
                recording = false
            }
            stopTalkback()
        }
        tab = newTab
    }

    val hdAvailable = config.subStreamPath != null

    val liveConfig =
        if (hdAvailable) {
            config.copy(rtspPath = if (liveHd) config.mainStreamPath else config.subStreamPath ?: config.mainStreamPath)
        } else {
            config
        }

    fun refreshVolume() {
        muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        volumePercent = getVolumePercent(audioManager)
    }

    fun setFullscreen(on: Boolean) {
        fullscreen = on
        val activity = context as? Activity ?: return
        activity.requestedOrientation = if (on) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val controller = WindowCompat.getInsetsController(
            activity.window,
            activity.window.decorView
        )
        if (on) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    BackHandler(enabled = fullscreen) {
        setFullscreen(false)
    }

    var livePlaying by remember { mutableStateOf(false) }

    // Câmera de outro celular sem som: pergunta ao celular o motivo e mostra.
    LaunchedEffect(config.host, config.rtspPath, config.password, livePlaying) {
        if (!livePlaying || config.rtspPath != PhoneLiveServer.PATH || config.host == "127.0.0.1") {
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(8_000)
        if (audioDetected) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            HubStatusProbe.fetch(config.host, config.password, config.rtspPort)
        }
        status = when (result) {
            is HubStatusProbe.Result.Ok -> {
                val mic = result.lines.firstOrNull { it.startsWith("Microfone:") } ?: "Microfone: não informado"
                val version = result.lines.firstOrNull { it.startsWith("Versão do app:") }.orEmpty()
                "Sem som deste celular • $mic" + if (version.isNotBlank()) " • $version" else ""
            }
            HubStatusProbe.Result.OldVersion ->
                "Sem som: o outro celular está com versão antiga do MeuCFTV. Atualize nele."
            else -> status
        }
    }

    val livePlayer: @Composable (Modifier) -> Unit = { modifier ->
        RtspPlayer(
            config = liveConfig,
            controller = streamController,
            onAudioDetected = {
                audioDetected = true
            },
            onStatus = {
                status = it
            },
            onPlayingChanged = { livePlaying = it },
            onRemote = { remote ->
                // Fora de casa: começa em SD (menos dados e conexão mais firme).
                if (remote && liveHd && !autoSdApplied && config.subStreamIsSilent && !muted && volumePercent > 0) {
                    // Yoosee com o som ligado: no SD ela fica muda, então continua em FHD.
                    status = "Em FHD para ter som. No SD gasta menos dados, mas esta câmera fica sem som."
                } else if (remote && liveHd && !autoSdApplied) {
                    autoSdApplied = true
                    liveHd = false
                    status = "Qualidade SD para economizar dados (toque em FHD para trocar)"
                }
            },
            modifier = modifier
        )
    }

    val liveState = LiveState(
        cameras = cameras,
        selectedId = selectedCameraId,
        cameraName = config.name,
        hdAvailable = hdAvailable,
        hd = liveHd,
        audioDetected = audioDetected,
        muted = muted,
        volumePercent = volumePercent,
        recording = recording,
        talking = talking,
        talkbackCodec = config.talkbackCodec,
        status = status,
        isPhoneCamera = config.rtspPath == PhoneLiveServer.PATH,
        playing = livePlaying,
        silentSd = hdAvailable && !liveHd && config.subStreamIsSilent
    )

    /** Pediu som e a câmera está no SD mudo: passa para FHD. */
    fun leaveSilentSd() {
        if (hdAvailable && !liveHd && config.subStreamIsSilent && !muted && volumePercent > 0 &&
            !streamController.isRecording()
        ) {
            liveHd = true
            audioDetected = false
            status = "Trocado para FHD: no SD esta câmera não envia som"
        }
    }

    val liveActions = LiveActions(
        onSelectCamera = { selectCamera(it) },
        onToggleHd = {
            if (streamController.isRecording()) {
                status = "Pare a gravação antes de trocar a qualidade"
            } else {
                liveHd = !liveHd
                audioDetected = false
                autoSdApplied = true // a escolha do usuário vale
                status = when {
                    liveHd -> "Qualidade alta (FHD)"
                    config.subStreamIsSilent -> "Qualidade econômica (SD): esta câmera fica sem som no SD"
                    else -> "Qualidade econômica (SD)"
                }
            }
        },
        onVolumeDown = {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
            refreshVolume()
        },
        onToggleMute = {
            val direction =
                if (audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
                    AudioManager.ADJUST_UNMUTE
                } else {
                    AudioManager.ADJUST_MUTE
                }
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                direction,
                0
            )
            refreshVolume()
            leaveSilentSd()
        },
        onVolumeUp = {
            audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI
            )
            refreshVolume()
            leaveSilentSd()
        },
        onToggleRecording = {
            if (streamController.isRecording()) {
                streamController.stopRecording { message ->
                    status = message
                }
                recording = false
            } else {
                recording = true
                streamController.startRecording(
                    context = context,
                    config = liveConfig
                ) { message ->
                    status = message
                    if (!streamController.isRecording()) {
                        recording = false
                    }
                }
            }
        },
        onSnapshot = {
            streamController.captureSnapshot(context) {
                status = it
            }
        },
        onTalkPress = {
            if (
                context.checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                startTalkbackIfPermitted()
            } else {
                microphonePermissionLauncher.launch(
                    Manifest.permission.RECORD_AUDIO
                )
            }
        },
        onTalkRelease = {
            stopTalkback()
        },
        onTalkbackCodecChange = { codec ->
            if (talking || talkback.isTalking()) {
                stopTalkback()
            }
            val updated = config.copy(
                talkbackCodec = codec
            )
            store.save(updated)
            selectedCameraId?.let { id ->
                registry.list().firstOrNull { it.id == id }?.let { saved ->
                    registry.upsert(saved.copy(config = saved.config.copy(talkbackCodec = codec)))
                }
            }
            cameras = registry.list()
            config = updated
            status = "Modo de fala: ${codec.displayName}"
        },
        onPtzMove = { pan, tilt ->
            scope.launch {
                status = "Movendo câmera..."
                runCatching {
                    onvif.moveFor(pan = pan, tilt = tilt)
                }.onSuccess {
                    status = "PTZ OK"
                }.onFailure {
                    status = "Falha PTZ: ${it.message ?: "erro desconhecido"}"
                }
            }
        },
        onPtzTest = {
            scope.launch {
                status = "Testando ONVIF..."
                runCatching {
                    onvif.testConnection()
                }.onSuccess {
                    status = it
                }.onFailure {
                    status = "Falha ONVIF: ${it.message ?: "erro desconhecido"}"
                }
            }
        },
        onOpenRecordings = {
            selectTab(TAB_RECORDINGS)
        },
        onToggleFullscreen = {
            setFullscreen(!fullscreen)
        },
        onMosaicChange = { on ->
            if (on) stopLiveActivity()
        }
    )

    if (fullscreen && tab == TAB_LIVE && config.isConfigured) {
        FullscreenLive(
            state = liveState,
            actions = liveActions,
            player = livePlayer
        )
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(R.drawable.logo_shield),
                            contentDescription = "MeuCFTV Hub",
                            modifier = Modifier.size(38.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                "MeuCFTV Hub",
                                style = MaterialTheme.typography.titleLarge
                            )
                            if (config.isConfigured) {
                                Text(
                                    text = config.name,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (hubEnabled) {
                        Text(
                            "● Hub",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(end = 16.dp)
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == TAB_LIVE,
                    onClick = { selectTab(TAB_LIVE) },
                    icon = { Text("📹") },
                    label = { Text("Ao vivo") }
                )
                NavigationBarItem(
                    selected = tab == TAB_RECORDINGS,
                    onClick = { selectTab(TAB_RECORDINGS) },
                    icon = { Text("🎞️") },
                    label = { Text("Gravações") }
                )
                NavigationBarItem(
                    selected = tab == TAB_SETTINGS,
                    onClick = { selectTab(TAB_SETTINGS) },
                    icon = { Text("⚙️") },
                    label = { Text("Configurações") }
                )
            }
        }
    ) { innerPadding ->
        key(tab) {
            Column(
                modifier = Modifier
                    .padding(innerPadding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(if (tab == TAB_LIVE) 0.dp else 16.dp),
                verticalArrangement = Arrangement.spacedBy(if (tab == TAB_LIVE) 0.dp else 14.dp)
            ) {
                when (tab) {
                    TAB_LIVE -> {
                        if (config.isConfigured) {
                            LiveScreen(
                                state = liveState,
                                actions = liveActions,
                                player = livePlayer
                            )
                        } else {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "Cadastre a câmera para iniciar",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    Text(
                                        "Em Configurações > Câmeras, toque em Procurar na rede " +
                                            "ou adicione manualmente com o IP e a senha NVR."
                                    )
                                    Button(onClick = { selectTab(TAB_SETTINGS) }) {
                                        Text("Abrir Configurações")
                                    }
                                }
                            }
                        }
                    }

                    TAB_RECORDINGS -> {
                        RecordingsScreen(
                            hubEnabled = hubEnabled,
                            onOpenSettings = { selectTab(TAB_SETTINGS) },
                            preferredCamera = if (config.isConfigured) {
                                PhoneCameraSync.cloudFolder(context, config)
                            } else {
                                null
                            },
                            cameras = cameras
                        )
                    }

                    else -> {
                        Image(
                            painter = painterResource(R.drawable.logo_full),
                            contentDescription = "MeuCFTV Hub",
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(150.dp)
                        )

                        UpdateCard()

                        if (SupabaseConfig.isReady) {
                            AccountCard(onCamerasChanged = { refreshCameras() })
                        }

                        CamerasManagerCard(
                            cameras = cameras,
                            selectedId = selectedCameraId,
                            phoneCamera = phoneCamera,
                            onSave = { camera ->
                                if (camera.config.rtspPath == PhoneLiveServer.PATH) {
                                    PhoneCameraSync.undismiss(context, camera.config.password)
                                }
                                val wasEmpty = cameras.isEmpty()
                                val isSelected = camera.id == selectedCameraId
                                if (isSelected) stopLiveActivity()
                                // IP trocado à mão pode ser outra câmera: reaprende a identidade dela.
                                val previousHost = cameras.firstOrNull { it.id == camera.id }?.config?.host
                                val saved = registry.upsert(
                                    if (previousHost != null && previousHost != camera.config.host) {
                                        camera.copy(config = camera.config.copy(deviceId = ""))
                                    } else {
                                        camera
                                    }
                                )
                                refreshCameras()
                                if (isSelected) audioDetected = false
                                status = "Câmera ${saved.config.name} salva"
                                reloadHubDvr()
                                if (wasEmpty) tab = TAB_LIVE
                            },
                            onRemove = { camera ->
                                if (camera.id == selectedCameraId) stopLiveActivity()
                                registry.remove(camera.id)
                                if (camera.id == PhoneCameraSync.LOCAL_ID) {
                                    // Câmera DESTE celular: desliga, senão ela volta sozinha na lista.
                                    val off = PhoneCameraStore(context).load().copy(enabled = false)
                                    PhoneCameraStore(context).save(off)
                                    phoneCamera = off
                                } else if (camera.config.rtspPath == PhoneLiveServer.PATH) {
                                    val others = registry.list().any {
                                        it.config.rtspPath == PhoneLiveServer.PATH &&
                                            it.config.password == camera.config.password
                                    }
                                    // Removeu a última entrada deste celular: não recriar sozinha.
                                    if (!others) PhoneCameraSync.dismiss(context, camera.config.password)
                                }
                                refreshCameras()
                                status = if (camera.id == PhoneCameraSync.LOCAL_ID) {
                                    "Câmera deste celular desligada e removida da lista. As outras câmeras continuam." +
                                        if (hubEnabled) " Se este celular não fica em casa, pode tocar em Parar Hub." else ""
                                } else {
                                    "Câmera ${camera.config.name} removida"
                                }
                                reloadHubDvr()
                            },
                            onToggleDvr = { camera ->
                                registry.upsert(camera.copy(recordInDvr = !camera.recordInDvr))
                                refreshCameras()
                                reloadHubDvr()
                            },
                            onSelect = { camera ->
                                selectCamera(camera)
                                tab = TAB_LIVE
                            },
                            isHub = hubEnabled
                        )

                        if (config.isConfigured) {
                            HubCard(
                                enabled = hubEnabled,
                                addresses = hubAddresses,
                                onToggle = {
                                    if (hubEnabled) {
                                        stopHub()
                                    } else {
                                        startHub()
                                    }
                                },
                                onRefresh = {
                                    hubAddresses =
                                        HubNetworkInfo.addresses()

                                    status =
                                        if (
                                            hubAddresses.any {
                                                it.isTailscale
                                            }
                                        ) {
                                            "Endereço remoto do Hub atualizado"
                                        } else {
                                            "Endereços do Hub atualizados"
                                        }
                                }
                            )
                        }

                        PhoneCameraCard(
                            hubEnabled = hubEnabled,
                            cloudVersion = cloudVersion,
                            onChanged = { settings ->
                                phoneCamera = settings
                                reloadHubDvr()
                            },
                            onStartHub = { startHub() },
                            onAddLocal = { settings ->
                                registry.upsert(
                                    SavedCamera(
                                        id = PhoneCameraSync.LOCAL_ID,
                                        config = CameraConfig(
                                            name = settings.name,
                                            host = "127.0.0.1",
                                            rtspPort = PhoneLiveServer.PORT,
                                            onvifPort = PhoneLiveServer.PORT,
                                            rtspPath = PhoneLiveServer.PATH,
                                            rtspUser = PhoneLiveServer.USER,
                                            onvifUser = PhoneLiveServer.USER,
                                            password = settings.livePassword
                                        ),
                                        recordInDvr = false
                                    )
                                )
                                refreshCameras()
                                status = "Câmera do celular adicionada ao Ao vivo"
                            }
                        )

                        CloudSettingsCard(
                            hubEnabled = hubEnabled,
                            onChanged = { cloudVersion += 1 }
                        )

                        RemoteAccessCard(hubEnabled = hubEnabled)

                        if (status.isNotBlank()) {
                            Text(
                                text = status,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HubCard(
    enabled: Boolean,
    addresses: List<HubAddress>,
    onToggle: () -> Unit,
    onRefresh: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement =
                Arrangement.spacedBy(8.dp)
        ) {
            Text(
                "MeuCFTV Hub",
                style =
                    MaterialTheme.typography
                        .titleMedium
            )

            Text(
                if (enabled) {
                    "● Hub ativo em segundo plano"
                } else {
                    "Hub desligado"
                },
                style =
                    MaterialTheme.typography
                        .bodyMedium
            )

            Text(
                "Este celular funciona como gateway da câmera. " +
                    "Deixe-o em casa, no mesmo Wi-Fi da câmera e conectado ao carregador.",
                style =
                    MaterialTheme.typography
                        .bodySmall
            )

            Row(
                horizontalArrangement =
                    Arrangement.spacedBy(
                        10.dp
                    )
            ) {
                Button(
                    onClick = onToggle
                ) {
                    Text(
                        if (enabled) {
                            "Parar Hub"
                        } else {
                            "Iniciar Hub"
                        }
                    )
                }

                OutlinedButton(
                    onClick = onRefresh
                ) {
                    Text("Atualizar IPs")
                }
            }

            if (addresses.isEmpty()) {
                Text(
                    "Nenhum endereço IPv4 disponível.",
                    style =
                        MaterialTheme.typography
                            .bodySmall
                )
            } else {
                addresses.forEach {
                    address ->

                    Text(
                        (
                            if (
                                address.isTailscale
                            ) {
                                "Tailscale"
                            } else {
                                address.interfaceName
                            }
                            ) +
                            ": " +
                            address.address,
                        style =
                            MaterialTheme.typography
                                .bodySmall
                    )
                }
            }

            val remote =
                addresses.firstOrNull {
                    it.isTailscale
                }

            if (remote != null) {
                Text(
                    "No celular remoto: Host " +
                        remote.address +
                        " • RTSP " +
                        HubService.RTSP_PROXY_PORT +
                        " • ONVIF " +
                        HubService.ONVIF_PROXY_PORT +
                        ". Mantenha caminho e credenciais da câmera.",
                    style =
                        MaterialTheme.typography
                            .bodySmall
                )
            } else {
                Text(
                    "O seu celular liga neste Hub pela internet (Configurações > " +
                        "Acesso remoto). Não precisa de Tailscale.",
                    style =
                        MaterialTheme.typography
                            .bodySmall
                )
            }

            Text(
                "O Hub inicia novamente após reiniciar o aparelho enquanto estiver habilitado.",
                style =
                    MaterialTheme.typography
                        .bodySmall
            )

            if (enabled) {
                HubKeepAliveSection()
                PowerOutageSection()
            }
        }
    }
}

@Composable
private fun CameraMediaControls(
    audioDetected: Boolean,
    muted: Boolean,
    volumePercent: Int,
    recording: Boolean,
    talking: Boolean,
    talkbackCodec: TalkbackCodec,
    onTalkbackCodecChange: (TalkbackCodec) -> Unit,
    onVolumeDown: () -> Unit,
    onToggleMute: () -> Unit,
    onVolumeUp: () -> Unit,
    onTalkPress: () -> Unit,
    onTalkRelease: () -> Unit,
    onSnapshot: () -> Unit,
    onToggleRecording: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "Áudio e mídia",
                style = MaterialTheme.typography.titleMedium
            )

            Text(
                if (audioDetected) {
                    "Áudio da câmera detectado • volume $volumePercent%"
                } else {
                    "Aguardando áudio da câmera • volume $volumePercent%"
                },
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(onClick = onVolumeDown) {
                    Text("Vol −")
                }

                FilledTonalButton(onClick = onToggleMute) {
                    Text(if (muted) "Ativar som" else "Mudo")
                }

                FilledTonalButton(onClick = onVolumeUp) {
                    Text("Vol +")
                }
            }

            PressToTalkButton(
                talking = talking,
                onPress = onTalkPress,
                onRelease = onTalkRelease
            )

            Text(
                "Codec de fala para a câmera",
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TalkbackCodec.entries.forEach { codec ->
                    OutlinedButton(
                        onClick = {
                            onTalkbackCodecChange(codec)
                        }
                    ) {
                        Text(
                            if (codec == talkbackCodec) {
                                "✓ " + when (codec) {
                                    TalkbackCodec.PCM16 -> "PCM"
                                    TalkbackCodec.G711A -> "G711A"
                                    TalkbackCodec.G711U -> "G711U"
                                }
                            } else {
                                when (codec) {
                                    TalkbackCodec.PCM16 -> "PCM"
                                    TalkbackCodec.G711A -> "G711A"
                                    TalkbackCodec.G711U -> "G711U"
                                }
                            }
                        )
                    }
                }
            }

            Text(
                "Segure o microfone por alguns segundos. O status mostra " +
                    "pacotes enviados e nível captado.",
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(onClick = onSnapshot) {
                    Text("Foto")
                }

                Button(onClick = onToggleRecording) {
                    Text(if (recording) "Parar REC" else "Gravar")
                }
            }

            if (recording) {
                Text(
                    "● REC • arquivo criado no armazenamento interno",
                    style = MaterialTheme.typography.labelLarge
                )
            }

            Text(
                "Vídeos: Armazenamento interno > Movies > MeuCFTV",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun PressToTalkButton(
    talking: Boolean,
    onPress: () -> Unit,
    onRelease: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = if (talking) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.secondaryContainer
        },
        modifier = Modifier.pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    onPress()
                    try {
                        tryAwaitRelease()
                    } finally {
                        onRelease()
                    }
                }
            )
        }
    ) {
        Text(
            text = if (talking) {
                "🎙 Falando... solte para parar"
            } else {
                "🎤 Segure para falar"
            },
            modifier = Modifier.padding(
                horizontal = 24.dp,
                vertical = 14.dp
            )
        )
    }
}

private fun getVolumePercent(audioManager: AudioManager): Int {
    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        .coerceAtLeast(1)
    val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
    return ((current.toFloat() / max.toFloat()) * 100f).toInt()
}

@Composable
private fun PtzControls(
    onMove: (Float, Float) -> Unit,
    onTest: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Controle PTZ", style = MaterialTheme.typography.titleMedium)

            FilledTonalButton(onClick = { onMove(0f, 0.45f) }) {
                Text("▲")
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = { onMove(-0.45f, 0f) }) {
                    Text("◀")
                }
                FilledTonalButton(onClick = { onMove(0f, -0.45f) }) {
                    Text("▼")
                }
                FilledTonalButton(onClick = { onMove(0.45f, 0f) }) {
                    Text("▶")
                }
            }

            OutlinedButton(onClick = onTest) {
                Text("Testar ONVIF")
            }
        }
    }
}

@Composable
internal fun CameraSettings(
    current: CameraConfig,
    onSave: (CameraConfig) -> Unit,
    title: String = "Configuração da câmera",
    onCancel: (() -> Unit)? = null
) {
    var draft by remember(current) { mutableStateOf(current) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium
            )

            if (draft.rtspPath != PhoneLiveServer.PATH) {
                Text("App / marca da câmera", style = MaterialTheme.typography.bodySmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CameraBrand.entries.forEach { option ->
                        FilterChip(
                            selected = draft.brand == option.id,
                            onClick = {
                                // Troca a marca: preenche portas, usuário e caminhos padrão dela.
                                draft = draft.copy(
                                    brand = option.id,
                                    onvifPort = option.onvifPort,
                                    rtspUser = option.user,
                                    onvifUser = if (option == CameraBrand.YOOSEE) "administrator" else option.user,
                                    rtspPath = option.fill(option.mainPaths.first(), option.user, draft.password),
                                    subPath = option.fill(option.subPaths.first(), option.user, draft.password)
                                )
                            },
                            label = { Text(option.label) }
                        )
                    }
                }
                Text(CameraBrand.byId(draft.brand).passwordHint, style = MaterialTheme.typography.bodySmall)
            }

            OutlinedTextField(
                value = draft.name,
                onValueChange = { draft = draft.copy(name = it) },
                label = { Text("Nome") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = draft.host,
                onValueChange = { draft = draft.copy(host = it.trim()) },
                label = { Text("IP / Host") },
                placeholder = { Text("192.168.x.x") },
                modifier = Modifier.fillMaxWidth()
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = draft.rtspPort.toString(),
                    onValueChange = {
                        draft = draft.copy(
                            rtspPort = it.toIntOrNull() ?: draft.rtspPort
                        )
                    },
                    label = { Text("RTSP") },
                    modifier = Modifier.weight(1f)
                )

                OutlinedTextField(
                    value = draft.onvifPort.toString(),
                    onValueChange = {
                        draft = draft.copy(
                            onvifPort = it.toIntOrNull() ?: draft.onvifPort
                        )
                    },
                    label = { Text("ONVIF") },
                    modifier = Modifier.weight(1f)
                )
            }

            OutlinedTextField(
                value = draft.rtspPath,
                onValueChange = { draft = draft.copy(rtspPath = it) },
                label = { Text("Caminho RTSP (HD)") },
                placeholder = { Text("/onvif1") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = draft.subPath,
                onValueChange = { draft = draft.copy(subPath = it) },
                label = { Text("Caminho da imagem leve (SD), opcional") },
                placeholder = { Text(draft.subStreamPath ?: "/onvif2") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = draft.rtspUser,
                onValueChange = { draft = draft.copy(rtspUser = it) },
                label = { Text("Usuário RTSP") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = draft.onvifUser,
                onValueChange = { draft = draft.copy(onvifUser = it) },
                label = { Text("Usuário ONVIF") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = draft.password,
                onValueChange = { newPassword ->
                    // Câmeras iCSee levam a senha dentro do caminho: atualiza junto.
                    val old = draft.password
                    fun swap(path: String): String =
                        if (draft.brand == CameraBrand.ICSEE.id) {
                            path.replace("password=$old&", "password=$newPassword&")
                                .replace("password=${old}_", "password=${newPassword}_")
                        } else {
                            path
                        }
                    draft = draft.copy(
                        password = newPassword,
                        rtspPath = swap(draft.rtspPath),
                        subPath = swap(draft.subPath)
                    )
                },
                label = { Text(if (draft.brand == "yoosee") "Senha NVR" else "Senha") },
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )

            if (draft.rtspPath != PhoneLiveServer.PATH) {
                Text("Acesso pela internet (porta aberta no roteador)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Opcional. Use quando não houver um celular Hub na rede desta câmera. No roteador " +
                        "da casa dela, redirecione uma porta externa para ${draft.host.ifBlank { "o IP da câmera" }}:" +
                        "${draft.rtspPort} (vídeo) e outra para a porta ${draft.onvifPort} (PTZ). " +
                        "Depois, informe o DDNS do roteador (ou o IP de internet fixo da casa).",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = draft.publicHost,
                    onValueChange = { draft = draft.copy(publicHost = it.trim()) },
                    label = { Text("DDNS ou IP de internet") },
                    placeholder = { Text("casa.ddns.net") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = if (draft.publicRtspPort > 0) draft.publicRtspPort.toString() else "",
                        onValueChange = { draft = draft.copy(publicRtspPort = it.toIntOrNull() ?: 0) },
                        label = { Text("Porta externa vídeo") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = if (draft.publicOnvifPort > 0) draft.publicOnvifPort.toString() else "",
                        onValueChange = { draft = draft.copy(publicOnvifPort = it.toIntOrNull() ?: 0) },
                        label = { Text("Porta externa PTZ") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (draft.publicRtspPort > 0 && SupabaseConfig.isReady) {
                    Text(
                        if (draft.publicIp.isNotBlank()) {
                            "IP de internet aprendido: ${draft.publicIp} (em ${HubHealth.clock(draft.publicIpAt)})"
                        } else {
                            "IP de internet ainda não aprendido: abra o app uma vez no Wi‑Fi desta câmera, " +
                                "logado na conta."
                        },
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Text(
                "Codec do microfone / talkback",
                style = MaterialTheme.typography.bodySmall
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TalkbackCodec.entries.forEach { codec ->
                    OutlinedButton(
                        onClick = {
                            draft = draft.copy(
                                talkbackCodec = codec
                            )
                        }
                    ) {
                        Text(
                            if (draft.talkbackCodec == codec) {
                                "✓ " + when (codec) {
                                    TalkbackCodec.PCM16 -> "PCM"
                                    TalkbackCodec.G711A -> "G711A"
                                    TalkbackCodec.G711U -> "G711U"
                                }
                            } else {
                                when (codec) {
                                    TalkbackCodec.PCM16 -> "PCM"
                                    TalkbackCodec.G711A -> "G711A"
                                    TalkbackCodec.G711U -> "G711U"
                                }
                            }
                        )
                    }
                }
            }

            Button(
                onClick = { onSave(draft) },
                enabled = draft.isConfigured,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Salvar câmera")
            }

            if (onCancel != null) {
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Cancelar")
                }
            }
        }
    }
}
