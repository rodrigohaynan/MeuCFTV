package com.rodrigohaynan.meucftv

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.util.Locale

/**
 * Temperatura do celular Hub. Um celular antigo filmando 24 h na tomada pode esquentar até
 * o Android desligá-lo; antes disso, a gravação passa para uma imagem mais leve.
 */
object DeviceHeat {
    private const val HOT_C = 45f
    private const val COOL_C = 41f

    @Volatile var celsius = 0f
        private set
    @Volatile var hot = false
        private set

    fun refresh(context: Context): Boolean {
        val battery = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        celsius = (battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val severe = Build.VERSION.SDK_INT >= 29 && runCatching {
            context.getSystemService(PowerManager::class.java).currentThermalStatus >=
                PowerManager.THERMAL_STATUS_SEVERE
        }.getOrDefault(false)
        hot = next(hot, celsius, severe)
        return hot
    }

    /** Liga acima de 45 °C e só desliga abaixo de 41 °C, para não ficar trocando toda hora. */
    internal fun next(wasHot: Boolean, celsius: Float, severe: Boolean): Boolean =
        severe || if (wasHot) celsius > COOL_C else celsius >= HOT_C

    fun statusLine(): String =
        if (celsius <= 0f) "" else String.format(Locale("pt", "BR"), "Temperatura: %.0f °C", celsius) +
            if (hot) " (quente: gravando em imagem leve; tire do sol e da capinha)" else ""
}
