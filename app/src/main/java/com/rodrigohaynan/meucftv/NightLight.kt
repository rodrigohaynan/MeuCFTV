package com.rodrigohaynan.meucftv

/**
 * Decide quando acender a lanterna da câmera do celular.
 *
 * Não tem contato com o Android: recebe o que a câmera mediu e responde se a luz deve ficar acesa.
 */
internal class NightLight {
    /** Está escuro? Só é medido com a lanterna apagada. */
    var dark = false
        private set
    private var motionUntil = 0L
    private var manualUntil = 0L

    /** Quanto a câmera precisou "forçar" para enxergar: tempo de exposição (ms) x ISO. */
    fun measure(exposureMs: Float, iso: Int) {
        val effort = exposureMs * iso
        dark = if (dark) effort > LEAVE_DARK else effort >= ENTER_DARK
    }

    /** Aparelhos que não informam exposição/ISO: usa o brilho médio da imagem (0..255). */
    fun measureBrightness(mean: Int) {
        dark = if (dark) mean < 75 else mean < 50
    }

    fun onMotion(now: Long, lit: Boolean) {
        if (dark || lit) motionUntil = now + MOTION_MS
    }

    fun turnOn(now: Long) {
        manualUntil = now + MANUAL_MS
    }

    fun turnOff() {
        manualUntil = 0L
        motionUntil = 0L
    }

    fun wanted(now: Long, motionEnabled: Boolean, allowed: Boolean): Boolean =
        allowed && (now < manualUntil || (motionEnabled && now < motionUntil))

    companion object {
        /** Fica acesa por este tempo depois do último movimento. */
        const val MOTION_MS = 30_000L
        /** Ligada pelo botão, apaga sozinha (bateria e calor). */
        const val MANUAL_MS = 5 * 60_000L
        const val ENTER_DARK = 24_000f
        const val LEAVE_DARK = 12_000f
    }
}

/** Situação da luz do celular-câmera, trocada entre os celulares num cabeçalho de texto. */
data class PhoneLightState(
    val available: Boolean = false,
    val on: Boolean = false,
    val motion: Boolean = false,
    val dark: Boolean = false
) {
    fun encode(): String {
        fun bit(value: Boolean) = if (value) 1 else 0
        return "available=${bit(available)};on=${bit(on)};motion=${bit(motion)};dark=${bit(dark)}"
    }

    companion object {
        const val HEADER = "X-MeuCFTV-Light"
        const val ON = "on"
        const val OFF = "off"
        const val MOTION_ON = "motion-on"
        const val MOTION_OFF = "motion-off"

        fun decode(text: String): PhoneLightState {
            val values = text.split(';').associate { it.substringBefore('=').trim() to (it.substringAfter('=').trim() == "1") }
            return PhoneLightState(
                available = values["available"] == true,
                on = values["on"] == true,
                motion = values["motion"] == true,
                dark = values["dark"] == true
            )
        }
    }
}
