package com.rodrigohaynan.meucftv

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class HubService : Service() {

    private val running =
        AtomicBoolean(false)

    private var rtspRelay:
        TcpRelayServer? = null

    private var onvifRelay:
        TcpRelayServer? = null

    private var wakeLock:
        PowerManager.WakeLock? = null

    private var wifiLock:
        WifiManager.WifiLock? = null

    private var intentionalStop =
        false

    private val dvrRecorders =
        ArrayList<DvrRecorder>()

    private var phoneRecorder:
        PhoneCameraRecorder? = null

    private var phoneSlug = ""

    // A câmera/microfone do celular só podem ser ligados com o app aberto
    // (regra do Android 11+). Fica true quando o pedido vem da tela.
    private var cameraAllowed =
        false

    private var cameraForegroundActive =
        false

    private var dvrUploader:
        DvrUploader? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (
            intent?.action ==
            ACTION_STOP
        ) {
            intentionalStop = true

            HubPreferences(this)
                .setEnabled(false)

            stopHub()
            stopForeground(
                STOP_FOREGROUND_REMOVE
            )
            stopSelf()

            return START_NOT_STICKY
        }

        if (
            intent?.getBooleanExtra(EXTRA_FROM_UI, false) == true
        ) {
            cameraAllowed = true
        }

        if (
            intent?.action ==
            ACTION_RELOAD_DVR
        ) {
            if (running.get()) {
                startForegroundCompat()
                stopDvr()
                startDvr()
                return START_STICKY
            }

            if (!HubPreferences(this).isEnabled()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        if (
            intent?.action ==
            ACTION_ENSURE_PHONE_CAMERA
        ) {
            if (running.get()) {
                if (phoneRecorder == null) {
                    startForegroundCompat()
                }
                startPhoneCamera(
                    CloudStore(this).load(),
                    File(filesDir, "dvr_outbox")
                )
                return START_STICKY
            }

            if (!HubPreferences(this).isEnabled()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            // O Hub deveria estar ligado mas o serviço tinha parado
            // (ex.: depois de atualizar o app): segue para ligar tudo.
        }

        intentionalStop = false

        startForegroundCompat()

        if (
            running.compareAndSet(
                false,
                true
            )
        ) {
            val reason = when {
                intent == null -> "pelo próprio Android"
                intent.getStringExtra(EXTRA_REASON) != null -> intent.getStringExtra(EXTRA_REASON).orEmpty()
                intent.getBooleanExtra(EXTRA_FROM_UI, false) -> "ao abrir o app"
                else -> "automaticamente"
            }
            HubHealth.markStarted(this, reason)
            startHub()
        }

        HubPreferences(this)
            .setEnabled(true)

        return START_STICKY
    }

    override fun onDestroy() {
        stopHub()

        if (!intentionalStop) {
            // Keep the preference enabled so Android can restart a sticky Hub.
            HubPreferences(this)
                .setEnabled(true)
        }

        super.onDestroy()
    }

    override fun onBind(
        intent: Intent?
    ): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Alguns fabricantes encerram o serviço ao arrastar o app dos recentes.
        if (!intentionalStop && HubPreferences(this).isEnabled()) {
            HubWatchdog.schedule(this, 5_000L)
        }
        super.onTaskRemoved(rootIntent)
    }

    private val heartbeat = android.os.Handler(android.os.Looper.getMainLooper())

    private var autoResumeTried = false

    private fun startHub() {
        acquireLocks()
        aliveFlag = true

        // Vigia: religa o Hub se o Android fechar o app.
        HubWatchdog.schedule(this)
        heartbeat.removeCallbacksAndMessages(null)
        heartbeat.post(object : Runnable {
            var minutes = 0
            override fun run() {
                HubHealth.ping(this@HubService)
                applyOutageMode()
                DvrStatus.outage = if (PowerOutage.active) PowerOutage.statusLine(this@HubService) else ""
                if (PowerOutage.active) updateNotification()
                // A cada 12 h: mantém a conta (Supabase grátis) ativa e o IP de internet das câmeras em dia.
                if (minutes % 720 == 0) {
                    Thread({
                        AccountSync.keepAlive(this@HubService)
                        AccountSync.learnPublicIps(this@HubService)
                    }, "MeuCFTV-Conta").start()
                }
                minutes++
                heartbeat.postDelayed(this, 60_000L)
            }
        })

        PhoneLiveServer.statusProvider = { hubStatusText() }

        rtspRelay = TcpRelayServer(
            listenPort =
                RTSP_PROXY_PORT,
            targetProvider = {
                val config =
                    SecureCameraStore(this)
                        .load()

                config.host to
                    config.rtspPort
            }
        ).also {
            it.start()
        }

        onvifRelay = TcpRelayServer(
            listenPort =
                ONVIF_PROXY_PORT,
            targetProvider = {
                val config =
                    SecureCameraStore(this)
                        .load()

                config.host to
                    config.onvifPort
            }
        ).also {
            it.start()
        }

        startDvr()

        // Acesso remoto: atende celulares fora de casa (sem Tailscale).
        RemoteAccessHost.start(this) { PhoneCameraStore(this).load().name }

        // Falta de energia: grava leve, pausa o acesso remoto e envia pelo 4G.
        PowerOutage.start(this) { onOutageChanged(it) }

        updateNotification()
    }

    private var remotePausedByOutage = false

    private fun onOutageChanged(active: Boolean) {
        if (!running.get()) return
        val saveBattery = PowerOutage.settings(this).saveBattery
        if (active && saveBattery && !remotePausedByOutage) {
            RemoteAccessHost.stop()
            remotePausedByOutage = true
        } else if ((!active || !saveBattery) && remotePausedByOutage) {
            RemoteAccessHost.start(this) { PhoneCameraStore(this).load().name }
            remotePausedByOutage = false
        }
        applyOutageMode()
        DvrStatus.outage = if (active) PowerOutage.statusLine(this) else ""
        updateNotification()
    }

    /** Escolhe como a câmera deste celular grava agora. */
    private fun applyOutageMode() {
        val recorder = phoneRecorder ?: return
        val mode = when {
            !PowerOutage.active -> PhoneCamMode.NORMAL
            PowerOutage.batteryPct in 0..PowerOutage.LOW_BATTERY_PCT -> PhoneCamMode.PAUSED
            PowerOutage.settings(this).saveBattery -> PhoneCamMode.SAVING
            else -> PhoneCamMode.NORMAL
        }
        if (recorder.mode != mode) {
            recorder.setMode(mode)
            updateNotification()
        }
    }

    private fun startDvr() {
        DvrStatus.clearCameras()
        DvrStatus.recorder = ""
        DvrStatus.uploader = ""

        val cloud =
            CloudStore(this).load()

        val outbox =
            File(filesDir, "dvr_outbox")

        val cloudReady =
            cloud.dvrEnabled && cloud.isConfigured

        if (!cloud.dvrEnabled) {
            DvrStatus.recorder =
                "DVR na nuvem desligado neste celular"
        } else if (!cloud.isConfigured) {
            DvrStatus.recorder =
                "DVR: conecte a nuvem (Google Drive ou R2) primeiro"
        }

        if (cloudReady) {
            val cameras =
                CameraRegistry(this)
                    .list()
                    .filter {
                        it.recordInDvr &&
                            it.config.isConfigured &&
                            // a câmera do próprio celular já é gravada direto
                            it.config.rtspPath != PhoneLiveServer.PATH
                    }

            val phoneEnabled =
                PhoneCameraStore(this)
                    .load()
                    .enabled

            if (cameras.isEmpty() && !phoneEnabled) {
                DvrStatus.recorder =
                    "DVR: nenhuma câmera marcada para gravar"
            } else {
                dvrUploader = DvrUploader(
                    ClipStores.create(this, cloud),
                    cloud.quotaBytes,
                    outbox,
                    hubInfo = { currentHubInfo() },
                    canUpload = { PowerOutage.uploadAllowed(this) },
                    onlyMotion = { PowerOutage.onlyMotionUploads() }
                ) {
                    DvrStatus.uploader = it
                }.also {
                    it.start()
                }

                cameras.forEach { camera ->
                    val name = camera.config.name
                    dvrRecorders += DvrRecorder(
                        camera.config,
                        cloud,
                        outbox
                    ) {
                        DvrStatus.setCamera(name, it)
                    }.also {
                        it.start()
                    }
                }
            }
        }

        // A câmera do celular transmite ao vivo mesmo sem nuvem;
        // os clipes só são gravados quando a nuvem está pronta.
        startPhoneCamera(
            cloud,
            outbox
        )
    }

    private fun startPhoneCamera(
        cloud: CloudConfig,
        outbox: File
    ) {
        if (phoneRecorder != null) {
            if (!PhoneLiveServer.isRunning) {
                val settings = PhoneCameraStore(this).load()
                PhoneLiveServer.start(settings.name, settings.livePassword)
            }
            return
        }

        val settings =
            PhoneCameraStore(this).load()

        if (!settings.enabled) return

        val label =
            "${settings.name} (este celular)"

        if (!cameraForegroundActive) {
            DvrStatus.setCamera(
                label,
                "abra o MeuCFTV neste celular para ligar a câmera"
            )
            // Com "Sobrepor a outros apps" liberado, o app se abre sozinho por
            // alguns segundos para religar a câmera; senão, avisa para tocar.
            if (autoResumeTried || !AutoResumeActivity.launch(this)) {
                notifyNeedsOpen(
                    this,
                    "O Hub foi religado, mas a câmera deste celular só volta com o app aberto. Toque aqui."
                )
            }
            autoResumeTried = true
            return
        }

        val usedSlugs =
            CameraRegistry(this)
                .list()
                .filter { it.config.rtspPath != PhoneLiveServer.PATH }
                .map { cameraSlug(it.config.name) }
                .toSet()

        var slug =
            cameraSlug(settings.name)

        if (slug in usedSlugs) {
            slug = "$slug-celular"
        }

        phoneSlug = slug
        phoneRecorder = PhoneCameraRecorder(
            context = this,
            settings = settings,
            slug = slug,
            cloud = cloud,
            outbox = outbox,
            recordClips = cloud.dvrEnabled && cloud.isConfigured
        ) {
            DvrStatus.setCamera(label, it)
        }.also {
            it.start()
        }
        applyOutageMode()

        PhoneLiveServer.start(
            settings.name,
            settings.livePassword
        )

        // Publica na nuvem como os outros celulares acham esta câmera ao vivo.
        val json = currentHubInfo()
        if (json != null && cloud.isConfigured) {
            Thread({
                runCatching { ClipStores.create(this, cloud).putHubInfo(json) }
            }, "MeuCFTV-HubInfo").start()
        }
    }

    /** Resumo para os outros celulares: o que está sendo gravado e enviado. */
    private fun hubStatusText(): String {
        val cloud = CloudStore(this).load()
        val head = when {
            !cloud.dvrEnabled -> "DVR na nuvem desligado neste celular"
            !cloud.isConfigured -> "DVR: conecte a nuvem (Google Drive ou R2) primeiro"
            cloud.isDrive -> "Nuvem: Google Drive ${cloud.driveEmail}".trim()
            else -> "Nuvem: Cloudflare R2"
        }
        val recording = CameraRegistry(this).list()
            .filter { it.recordInDvr && it.config.rtspPath != PhoneLiveServer.PATH }
            .joinToString(", ") { it.config.name }
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
            .getOrNull().orEmpty()
        val phone = PhoneCameraStore(this).load()
        val mic = if (phone.enabled) {
            "Microfone: " + if (phoneRecorder == null) "câmera do celular parada" else PhoneCameraRecorder.micStatus
        } else {
            ""
        }
        val keepAlive = if (HubWatchdog.isBatteryExempt(this)) "" else
            "Bateria: app COM restrição (o Android pode fechar o Hub)"
        return (
            listOf(
                "Versão do app: $version",
                keepAlive,
                HubHealth.lastGap(this).orEmpty(),
                PowerOutage.statusLine(this),
                "Acesso remoto: ${RemoteAccessHost.status}",
                head,
                "Marcadas para gravar: " + recording.ifBlank { "nenhuma câmera IP" },
                mic
            ) + DvrStatus.summary().lines()
            )
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n")
    }

    private fun currentHubInfo(): String? {
        if (phoneRecorder == null) return null
        val settings = PhoneCameraStore(this).load()
        return HubInfo.toJson(
            settings.name,
            settings.livePassword,
            HubNetworkInfo.addresses(),
            phoneSlug
        )
    }

    private fun stopDvr() {
        dvrRecorders.forEach { it.stop() }
        dvrRecorders.clear()

        phoneRecorder?.stop()
        phoneRecorder = null
        PhoneLiveServer.stop()

        dvrUploader?.stop()
        dvrUploader = null

        DvrStatus.clearCameras()
    }

    private fun stopHub() {
        running.set(false)
        aliveFlag = false
        heartbeat.removeCallbacksAndMessages(null)
        if (intentionalStop) {
            HubWatchdog.cancel(this)
            HubHealth.markStopped(this)
        }

        RemoteAccessHost.stop()
        PowerOutage.stop()
        remotePausedByOutage = false

        stopDvr()

        rtspRelay?.close()
        rtspRelay = null

        onvifRelay?.close()
        onvifRelay = null

        runCatching {
            if (
                wakeLock?.isHeld == true
            ) {
                wakeLock?.release()
            }
        }

        wakeLock = null

        runCatching {
            if (
                wifiLock?.isHeld == true
            ) {
                wifiLock?.release()
            }
        }

        wifiLock = null
    }

    private fun acquireLocks() {
        runCatching {
            val power =
                getSystemService(
                    POWER_SERVICE
                ) as PowerManager

            wakeLock =
                power.newWakeLock(
                    PowerManager
                        .PARTIAL_WAKE_LOCK,
                    "MeuCFTV:HubWakeLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }

        runCatching {
            val wifi =
                applicationContext
                    .getSystemService(
                        WIFI_SERVICE
                    ) as WifiManager

            wifiLock =
                wifi.createWifiLock(
                    WifiManager
                        .WIFI_MODE_FULL_HIGH_PERF,
                    "MeuCFTV:HubWifiLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    private fun startForegroundCompat() {
        val notification =
            buildNotification()

        if (
            Build.VERSION.SDK_INT <
            Build.VERSION_CODES.Q
        ) {
            startForeground(
                NOTIFICATION_ID,
                notification
            )
            cameraForegroundActive = true
            return
        }

        val baseType =
            ServiceInfo
                .FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

        if (
            Build.VERSION.SDK_INT <
            Build.VERSION_CODES.R
        ) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                baseType
            )
            cameraForegroundActive = true
            return
        }

        val phone =
            PhoneCameraStore(this).load()

        var types = baseType

        if (
            phone.enabled &&
            cameraAllowed &&
            checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA

            if (
                phone.recordAudio &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                types = types or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }

        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                types
            )
            cameraForegroundActive =
                (types and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) != 0
        } catch (error: Exception) {
            // O Android recusou câmera/microfone (ex.: app em segundo plano).
            startForeground(
                NOTIFICATION_ID,
                notification,
                baseType
            )
            cameraForegroundActive = false
        }
    }

    private fun updateNotification() {
        val manager =
            getSystemService(
                NOTIFICATION_SERVICE
            ) as NotificationManager

        manager.notify(
            NOTIFICATION_ID,
            buildNotification()
        )
    }

    private fun buildNotification():
        Notification {
        val openIntent =
            PendingIntent.getActivity(
                this,
                1,
                Intent(
                    this,
                    MainActivity::class.java
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )

        val stopIntent =
            PendingIntent.getService(
                this,
                2,
                Intent(
                    this,
                    HubService::class.java
                ).setAction(
                    ACTION_STOP
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )

        val remote =
            HubNetworkInfo
                .bestRemoteAddress()

        val text =
            if (PowerOutage.active) {
                "⚡ Falta de energia • bateria ${PowerOutage.batteryPct}% • " +
                    when {
                        phoneRecorder?.mode == PhoneCamMode.PAUSED -> "gravação pausada para poupar bateria"
                        phoneRecorder?.mode == PhoneCamMode.SAVING -> "gravando leve"
                        else -> "gravando"
                    }
            } else if (remote != null) {
                "Ativo • $remote • RTSP $RTSP_PROXY_PORT • ONVIF $ONVIF_PROXY_PORT" +
                    (if (dvrRecorders.isNotEmpty() || phoneRecorder != null) " • DVR nuvem" else "")
            } else {
                "Ativo • aguardando rede privada/Tailscale"
            }

        return Notification
            .Builder(
                this,
                CHANNEL_ID
            )
            .setSmallIcon(
                android.R.drawable
                    .presence_video_online
            )
            .setContentTitle(
                "MeuCFTV Hub"
            )
            .setContentText(text)
            .setContentIntent(
                openIntent
            )
            .setOngoing(true)
            .addAction(
                Notification.Action
                    .Builder(
                        null,
                        "Parar Hub",
                        stopIntent
                    )
                    .build()
            )
            .build()
    }

    private fun createNotificationChannel() {
        if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.O
        ) {
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "MeuCFTV Hub",
                    NotificationManager
                        .IMPORTANCE_LOW
                ).apply {
                    description =
                        "Gateway remoto da câmera"
                    setShowBadge(false)
                }

            val manager =
                getSystemService(
                    NOTIFICATION_SERVICE
                ) as NotificationManager

            manager.createNotificationChannel(
                channel
            )
        }
    }

    private class TcpRelayServer(
        private val listenPort: Int,
        private val targetProvider:
            () -> Pair<String, Int>
    ) : Closeable {

        private val active =
            AtomicBoolean(false)

        private val executor =
            Executors.newCachedThreadPool()

        @Volatile
        private var server:
            ServerSocket? = null

        fun start() {
            if (
                !active.compareAndSet(
                    false,
                    true
                )
            ) {
                return
            }

            executor.execute {
                val localServer =
                    ServerSocket()

                server = localServer

                try {
                    localServer.reuseAddress =
                        true

                    localServer.bind(
                        InetSocketAddress(
                            "0.0.0.0",
                            listenPort
                        )
                    )

                    while (
                        active.get()
                    ) {
                        val client =
                            localServer.accept()

                        executor.execute {
                            bridge(client)
                        }
                    }
                } catch (_: Exception) {
                    // Closing the ServerSocket is the normal stop path.
                } finally {
                    runCatching {
                        localServer.close()
                    }
                }
            }
        }

        private fun bridge(
            client: Socket
        ) {
            val target =
                targetProvider()

            if (
                target.first.isBlank()
            ) {
                runCatching {
                    client.close()
                }
                return
            }

            val upstream =
                Socket()

            try {
                client.tcpNoDelay = true
                client.keepAlive = true

                upstream.tcpNoDelay = true
                upstream.keepAlive = true

                upstream.connect(
                    InetSocketAddress(
                        target.first,
                        target.second
                    ),
                    7_000
                )

                val closed =
                    AtomicBoolean(false)

                fun closeBoth() {
                    if (
                        closed.compareAndSet(
                            false,
                            true
                        )
                    ) {
                        runCatching {
                            client.close()
                        }

                        runCatching {
                            upstream.close()
                        }
                    }
                }

                executor.execute {
                    try {
                        client
                            .getInputStream()
                            .copyTo(
                                upstream
                                    .getOutputStream(),
                                64 * 1024
                            )

                        upstream
                            .getOutputStream()
                            .flush()
                    } catch (_: Exception) {
                    } finally {
                        closeBoth()
                    }
                }

                try {
                    upstream
                        .getInputStream()
                        .copyTo(
                            client
                                .getOutputStream(),
                            64 * 1024
                        )

                    client
                        .getOutputStream()
                        .flush()
                } catch (_: Exception) {
                } finally {
                    closeBoth()
                }
            } catch (_: Exception) {
                runCatching {
                    client.close()
                }
                runCatching {
                    upstream.close()
                }
            }
        }

        override fun close() {
            active.set(false)

            runCatching {
                server?.close()
            }

            server = null

            executor.shutdownNow()
        }
    }

    companion object {
        const val ACTION_START =
            "com.rodrigohaynan.meucftv.HUB_START"

        const val ACTION_STOP =
            "com.rodrigohaynan.meucftv.HUB_STOP"

        const val ACTION_RELOAD_DVR =
            "com.rodrigohaynan.meucftv.HUB_RELOAD_DVR"

        const val ACTION_ENSURE_PHONE_CAMERA =
            "com.rodrigohaynan.meucftv.HUB_ENSURE_PHONE_CAMERA"

        const val EXTRA_FROM_UI =
            "from_ui"

        const val EXTRA_REASON =
            "reason"

        const val ALERT_NOTIFICATION_ID =
            4041

        private const val ALERT_CHANNEL_ID =
            "meucftv_hub_alerta"

        @Volatile
        private var aliveFlag = false

        fun isRunning(): Boolean = aliveFlag

        /** Aviso que chama a atenção: o Hub precisa que alguém abra o app. */
        fun notifyNeedsOpen(context: Context, text: String) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(
                    NotificationChannel(
                        ALERT_CHANNEL_ID,
                        "Avisos do Hub",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
                val open = PendingIntent.getActivity(
                    context,
                    3,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                manager.notify(
                    ALERT_NOTIFICATION_ID,
                    Notification.Builder(context, ALERT_CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.stat_notify_error)
                        .setContentTitle("MeuCFTV Hub")
                        .setContentText(text)
                        .setStyle(Notification.BigTextStyle().bigText(text))
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build()
                )
            }
        }

        const val RTSP_PROXY_PORT =
            8554

        const val ONVIF_PROXY_PORT =
            8500

        private const val CHANNEL_ID =
            "meucftv_hub"

        private const val NOTIFICATION_ID =
            4040
    }
}
