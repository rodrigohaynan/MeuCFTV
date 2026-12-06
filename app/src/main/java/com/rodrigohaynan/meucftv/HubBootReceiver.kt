package com.rodrigohaynan.meucftv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class HubBootReceiver :
    BroadcastReceiver() {

    override fun onReceive(
        context: Context,
        intent: Intent
    ) {
        // Religa o Hub depois de reiniciar o celular ou de atualizar o app
        // (a atualização encerra o serviço e o Android não o religa sozinho).
        if (
            intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val enabled =
            HubPreferences(context)
                .isEnabled()

        val configured =
            SecureCameraStore(context)
                .load()
                .isConfigured ||
                PhoneCameraStore(context).load().enabled

        if (
            enabled &&
            configured
        ) {
            HubWatchdog.schedule(context)
            runCatching {
                context
                    .startForegroundService(
                        Intent(
                            context,
                            HubService::class.java
                        ).setAction(
                            HubService
                                .ACTION_START
                        ).putExtra(
                            HubService.EXTRA_REASON,
                            if (intent.action == Intent.ACTION_BOOT_COMPLETED) "ao reiniciar o celular"
                            else "depois de atualizar o app"
                        )
                    )
            }
        }
    }
}
