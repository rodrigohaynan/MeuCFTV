package com.rodrigohaynan.meucftv

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Mantém o Hub de pé: a cada 10 minutos um alarme confere se o serviço está
 * rodando e religa se o Android (ou a "limpeza" do fabricante) o fechou.
 * Religar em segundo plano só é permitido se o app estiver fora da
 * otimização de bateria — por isso o app pede essa liberação.
 */
object HubWatchdog {
    private const val REQUEST = 4711
    private const val INTERVAL_MS = 10 * 60_000L
    const val ACTION_CHECK = "com.rodrigohaynan.meucftv.HUB_WATCHDOG"

    private fun pending(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            REQUEST,
            Intent(context, HubWatchdogReceiver::class.java).setAction(ACTION_CHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun schedule(context: Context, delayMs: Long = INTERVAL_MS) {
        runCatching {
            val alarms = context.getSystemService(AlarmManager::class.java)
            alarms.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pending(context)
            )
        }
    }

    fun cancel(context: Context) {
        runCatching { context.getSystemService(AlarmManager::class.java).cancel(pending(context)) }
    }

    fun isBatteryExempt(context: Context): Boolean =
        runCatching {
            context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)

    /** Tela do Android que pergunta se o app pode ficar sem restrição de bateria. */
    fun batteryExemptionIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))

    /** Xiaomi/Redmi/POCO: "Início automático". Outros: detalhes do app. */
    fun autostartIntents(context: Context): List<Intent> =
        listOf(
            Intent().setClassName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            ),
            Intent().setClassName(
                "com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity"
            ),
            Intent().setClassName(
                "com.huawei.systemmanager",
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
            ),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
        )

    fun isXiaomi(): Boolean =
        android.os.Build.MANUFACTURER.lowercase(Locale.ROOT).let {
            it.contains("xiaomi") || it.contains("redmi") || it.contains("poco")
        }
}

/** Registro simples de quando o Hub caiu e voltou, para explicar buracos nas gravações. */
object HubHealth {
    private const val PREFS = "meucftv_hub_health"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun clock(millis: Long): String =
        SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR")).format(Date(millis))

    /** Chamado ao ligar o Hub. Se a sessão anterior não foi parada pelo usuário, registra a queda. */
    fun markStarted(context: Context, reason: String) {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        val wasActive = p.getBoolean("active", false)
        val lastAlive = p.getLong("alive_at", 0L)
        val editor = p.edit()
        if (wasActive && lastAlive > 0 && now - lastAlive > 3 * 60_000L) {
            editor.putLong("gap_from", lastAlive)
                .putLong("gap_to", now)
                .putString("gap_reason", reason)
                .putInt("restarts", p.getInt("restarts", 0) + 1)
        }
        editor.putBoolean("active", true).putLong("alive_at", now).apply()
    }

    fun ping(context: Context) {
        prefs(context).edit().putLong("alive_at", System.currentTimeMillis()).apply()
    }

    fun markStopped(context: Context) {
        prefs(context).edit().putBoolean("active", false).apply()
    }

    /** Ex.: "O Android fechou o Hub de 05/12 06:08 até 05/12 20:50 (religado pelo app aberto)". */
    fun lastGap(context: Context): String? {
        val p = prefs(context)
        val from = p.getLong("gap_from", 0L)
        val to = p.getLong("gap_to", 0L)
        if (from <= 0 || to <= 0) return null
        val reason = p.getString("gap_reason", "").orEmpty()
        return "O Android fechou o Hub de ${clock(from)} até ${clock(to)}" +
            if (reason.isNotBlank()) " (religado $reason)" else ""
    }
}

class HubWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!HubPreferences(context).isEnabled()) return
        HubWatchdog.schedule(context)
        if (HubService.isRunning()) return

        val result = runCatching {
            context.startForegroundService(
                Intent(context, HubService::class.java)
                    .setAction(HubService.ACTION_START)
                    .putExtra(HubService.EXTRA_REASON, "pelo vigia automático")
            )
        }
        if (result.isFailure) {
            HubService.notifyNeedsOpen(
                context,
                "O Android fechou o Hub e não deixou religar sozinho. Toque para abrir e religar."
            )
        }
    }
}

/** Atalho para apagar o aviso "toque para religar" quando o app é aberto. */
fun clearHubAlert(context: Context) {
    runCatching {
        context.getSystemService(NotificationManager::class.java).cancel(HubService.ALERT_NOTIFICATION_ID)
    }
}
