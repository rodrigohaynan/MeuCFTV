package com.rodrigohaynan.meucftv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modo falta de energia: carregador desligado E Wi‑Fi sem internet ao mesmo tempo.
 *
 * Enquanto durar: a câmera do celular grava leve (480p, 10 quadros/s),
 * o acesso remoto pausa e, se houver chip com dados, os clipes sobem pelo 4G.
 * Com pouca bateria a gravação pausa para o celular não desligar e conseguir
 * enviar tudo quando a energia voltar.
 */
object PowerOutage {
    data class Settings(val saveBattery: Boolean, val use4g: Boolean)

    const val LOW_BATTERY_PCT = 15
    private const val ENTER_AFTER_MS = 40_000L
    private const val EXIT_AFTER_MS = 20_000L
    private const val PREFS = "meucftv_outage"

    @Volatile var active = false
        private set
    @Volatile var since = 0L
        private set
    @Volatile var batteryPct = -1
        private set
    @Volatile var plugged = true
        private set
    @Volatile var wifiInternet = true
        private set
    @Volatile var cellularStatus = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var onChange: ((Boolean) -> Unit)? = null
    private var receiver: BroadcastReceiver? = null
    private var candidateSince = 0L
    private var clearSince = 0L
    private var cellCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var cellNetwork: Network? = null
    /** Os dados móveis têm internet de verdade (o Android confirmou). */
    @Volatile private var cellValidated = false
    private var lastCellTry = 0L

    private val tick = object : Runnable {
        override fun run() {
            evaluate()
            main.postDelayed(this, 15_000L)
        }
    }

    // ---------- Preferências ----------

    fun settings(context: Context): Settings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Settings(
            saveBattery = prefs.getBoolean("save_battery", true),
            use4g = prefs.getBoolean("use_4g", true)
        )
    }

    fun setSaveBattery(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("save_battery", value).apply()
        main.post { onChange?.invoke(active) }
    }

    fun setUse4g(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("use_4g", value).apply()
        main.post {
            if (active && value) requestCellular() else if (!value) releaseCellular()
        }
    }

    /**
     * Conexão com a nuvem: na falta de energia sai pelo 4G; o resto do app (câmeras da
     * rede de casa, ao vivo) continua no Wi‑Fi.
     */
    fun openCloud(url: URL): HttpURLConnection {
        val network = cellNetwork
        return (if (active && network != null && cellValidated) network.openConnection(url) else url.openConnection())
            as HttpURLConnection
    }

    /**
     * A internet que o Android está usando agora é a do chip? Acontece também COM energia,
     * quando o Wi‑Fi de casa cai: sem conferir isso, o envio gastaria vários GB do plano por dia.
     */
    fun onMobileData(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    /** Pelo 4G sobem só os clipes com movimento; o resto espera o Wi‑Fi. */
    fun onlyMotionUploads(context: Context): Boolean =
        if (active) !wifiInternet else onMobileData(context)

    /** Pode enviar clipes agora? (com o 4G desligado, a fila espera o Wi‑Fi voltar) */
    fun uploadAllowed(context: Context): Boolean = when {
        !active -> !onMobileData(context) || settings(context).use4g
        wifiInternet -> true
        else -> settings(context).use4g && cellNetwork != null && cellValidated
    }

    // ---------- Monitor (roda junto com o Hub) ----------

    fun start(context: Context, onChange: (Boolean) -> Unit) {
        main.post {
            stopInternal()
            val appContext = context.applicationContext
            app = appContext
            this.onChange = onChange
            val newReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    evaluate()
                }
            }
            receiver = newReceiver
            runCatching {
                appContext.registerReceiver(
                    newReceiver,
                    IntentFilter().apply {
                        addAction(Intent.ACTION_POWER_CONNECTED)
                        addAction(Intent.ACTION_POWER_DISCONNECTED)
                    }
                )
            }
            main.post(tick)
        }
    }

    fun stop() {
        main.post { stopInternal() }
    }

    private fun stopInternal() {
        main.removeCallbacks(tick)
        val context = app
        receiver?.let { r -> runCatching { context?.unregisterReceiver(r) } }
        receiver = null
        releaseCellular()
        if (active && context != null) logEnd(context)
        active = false
        candidateSince = 0L
        clearSince = 0L
        onChange = null
    }

    private fun readState(context: Context) {
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        if (battery != null) {
            plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            batteryPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        wifiInternet = cm?.allNetworks.orEmpty().any { network ->
            val caps = cm?.getNetworkCapabilities(network) ?: return@any false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }

    private fun evaluate() {
        val context = app ?: return
        readState(context)
        val now = SystemClock.elapsedRealtime()

        if (!active) {
            if (!plugged && !wifiInternet) {
                if (candidateSince == 0L) candidateSince = now
                if (now - candidateSince >= ENTER_AFTER_MS) enter(context)
            } else {
                candidateSince = 0L
            }
        } else {
            // Voltou: o carregador recebeu energia ou o Wi‑Fi voltou a ter internet.
            if (plugged || wifiInternet) {
                if (clearSince == 0L) clearSince = now
                if (now - clearSince >= EXIT_AFTER_MS) exit(context)
            } else {
                clearSince = 0L
            }
            if (active && settings(context).use4g && cellCallback == null &&
                now - lastCellTry > 120_000L
            ) {
                requestCellular()
            }
        }
    }

    private fun enter(context: Context) {
        active = true
        since = System.currentTimeMillis()
        candidateSince = 0L
        clearSince = 0L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong("current_start", since).apply()
        cellularStatus = if (settings(context).use4g) "procurando dados móveis..." else "envio pelo 4G desligado"
        if (settings(context).use4g) requestCellular()
        onChange?.invoke(true)
    }

    private fun exit(context: Context) {
        logEnd(context)
        active = false
        clearSince = 0L
        releaseCellular()
        cellularStatus = ""
        onChange?.invoke(false)
    }

    private fun logEnd(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val start = prefs.getLong("current_start", since)
        if (start <= 0L) return
        prefs.edit()
            .putLong("last_start", start)
            .putLong("last_end", System.currentTimeMillis())
            .remove("current_start")
            .apply()
    }

    // ---------- 4G ----------

    private fun requestCellular() {
        val context = app ?: return
        if (cellCallback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        lastCellTry = SystemClock.elapsedRealtime()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Só os envios para a nuvem saem por aqui (ver openCloud).
                cellNetwork = network
                cellValidated = false
                cellularStatus = "conectando aos dados móveis..."
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (network != cellNetwork) return
                cellValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                cellularStatus = if (cellValidated) "enviando pelo 4G"
                else "dados móveis sem internet (sem plano ou sem sinal); clipes guardados no celular"
            }

            override fun onLost(network: Network) {
                if (cellNetwork == network) {
                    cellNetwork = null
                    cellValidated = false
                    cellularStatus = "sinal de dados móveis perdido; tentando de novo"
                }
            }

            override fun onUnavailable() {
                cellularStatus = "sem dados móveis (sem chip ou dados móveis desligados)"
                main.post { cellCallback = null }
            }
        }
        cellCallback = callback
        cellularStatus = "procurando dados móveis..."
        runCatching {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
                60_000
            )
        }.onFailure {
            cellularStatus = "não foi possível usar os dados móveis (${it.message ?: "?"})"
            cellCallback = null
        }
    }

    private fun releaseCellular() {
        val context = app ?: return
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        cellCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        cellCallback = null
        cellNetwork = null
        cellValidated = false
        // Versões antigas ligavam o app todo ao 4G: garante que isso foi desfeito.
        runCatching { if (cm.boundNetworkForProcess != null) cm.bindProcessToNetwork(null) }
    }

    // ---------- Textos ----------

    private fun clock(millis: Long): String =
        SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(millis))

    fun statusLine(context: Context): String {
        if (active) {
            val battery = if (batteryPct >= 0) " • bateria $batteryPct%" else ""
            val upload = if (settings(context).use4g) cellularStatus.ifBlank { "4G" }
            else "clipes guardados no celular até a energia voltar"
            return "⚡ Falta de energia desde ${clock(since)}$battery • $upload"
        }
        return lastOutage(context)?.let { "Última falta de energia: $it" }.orEmpty()
    }

    fun lastOutage(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val start = prefs.getLong("last_start", 0L)
        val end = prefs.getLong("last_end", 0L)
        if (start <= 0L || end <= start) return null
        val minutes = (end - start) / 60_000L
        val length = if (minutes >= 60) "${minutes / 60}h${"%02d".format(minutes % 60)}" else "${minutes} min"
        return "${clock(start)} → ${clock(end).substringAfter(' ')} ($length)"
    }
}
