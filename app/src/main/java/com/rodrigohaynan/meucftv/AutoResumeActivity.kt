package com.rodrigohaynan.meucftv

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager

/**
 * Tela invisível que o Hub abre sozinho depois de reiniciar o celular.
 * O Android só deixa ligar a câmera do celular com o app em primeiro plano;
 * esta tela aparece por alguns segundos (até sobre a tela de bloqueio),
 * religa a câmera e se fecha. Precisa da permissão "Sobrepor a outros apps".
 */
class AutoResumeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching {
            startService(
                Intent(this, HubService::class.java)
                    .setAction(HubService.ACTION_ENSURE_PHONE_CAMERA)
                    .putExtra(HubService.EXTRA_FROM_UI, true)
            )
        }
        clearHubAlert(this)
        // Dá tempo de o serviço ligar a câmera enquanto o app está na frente.
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 5_000L)
    }

    companion object {
        fun canAutoResume(context: Context): Boolean =
            runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

        fun overlayPermissionIntent(context: Context): Intent =
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))

        /** Tenta abrir esta tela a partir do serviço. Devolve false se o Android não deixou. */
        fun launch(context: Context): Boolean {
            if (!canAutoResume(context)) return false
            return runCatching {
                context.startActivity(
                    Intent(context, AutoResumeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            }.isSuccess
        }
    }
}
