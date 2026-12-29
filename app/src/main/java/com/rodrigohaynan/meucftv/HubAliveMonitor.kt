package com.rodrigohaynan.meucftv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * No celular que só assiste: a cada ~30 min confere o sinal de vida que o Hub deixa na nuvem
 * e avisa se ele sumiu (energia, internet ou app fechado) e quando volta.
 */
object HubAliveMonitor {
    private const val JOB_ID = 4712
    private const val PREFS = "meucftv_hub_monitor"
    private const val CHANNEL = "meucftv_hub_monitor"
    private const val NOTIFICATION_ID = 4042
    private const val EVERY_MS = 30 * 60_000L
    private const val SILENCE_MS = 20 * 60_000L

    enum class Action { NONE, WARN, BACK }

    /** Um aviso por queda: não repete enquanto o Hub continuar fora. */
    internal fun decide(lastAlive: Long, now: Long, warned: Boolean): Action = when {
        lastAlive <= 0L -> Action.NONE
        now - lastAlive > SILENCE_MS -> if (warned) Action.NONE else Action.WARN
        warned -> Action.BACK
        else -> Action.NONE
    }

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", enabled).putBoolean("warned", false).apply()
        schedule(context)
    }

    fun schedule(context: Context) {
        runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val wanted = isEnabled(context) && !HubPreferences(context).isEnabled()
            if (!wanted) {
                scheduler.cancel(JOB_ID)
            } else if (scheduler.getPendingJob(JOB_ID) == null) {
                scheduler.schedule(
                    JobInfo.Builder(JOB_ID, ComponentName(context, HubAliveJob::class.java))
                        .setPeriodic(EVERY_MS)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build()
                )
            }
        }
    }

    /** Fora da thread principal. */
    fun check(context: Context) {
        if (!isEnabled(context) || HubPreferences(context).isEnabled()) return
        val cloud = CloudStore(context).load()
        if (!cloud.isConfigured) return
        val alive = JSONObject(ClipStores.create(context, cloud).getText(Rtc.ALIVE_FILE) ?: return)
        if (alive.optString("device") == Rtc.deviceId(context)) return

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = alive.optLong("time")
        val hub = alive.optString("hub").ifBlank { "Hub" }
        when (decide(last, System.currentTimeMillis(), prefs.getBoolean("warned", false))) {
            Action.WARN -> {
                prefs.edit().putBoolean("warned", true).apply()
                notify(
                    context,
                    "O celular Hub está fora do ar",
                    "$hub não dá sinal desde ${Rtc.clock(last)}. Pode ter faltado energia ou internet em casa."
                )
            }
            Action.BACK -> {
                prefs.edit().putBoolean("warned", false).apply()
                notify(context, "O celular Hub voltou", "$hub está no ar de novo.")
            }
            Action.NONE -> Unit
        }
    }

    private fun notify(context: Context, title: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Hub fora do ar", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = PendingIntent.getActivity(
            context, 5, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
    }
}

class HubAliveJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            runCatching { HubAliveMonitor.check(applicationContext) }
            jobFinished(params, false)
        }, "MeuCFTV-SinalHub").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
