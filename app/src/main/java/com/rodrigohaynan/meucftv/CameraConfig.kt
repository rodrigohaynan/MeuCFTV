package com.rodrigohaynan.meucftv

enum class TalkbackCodec(
    val displayName: String
) {
    PCM16("PCM 16-bit"),
    G711A("G.711 A-law"),
    G711U("G.711 μ-law")
}

data class CameraConfig(
    val name: String = "Garagem",
    val host: String = "",
    val rtspPort: Int = 554,
    val onvifPort: Int = 5000,
    val rtspPath: String = "/onvif1",
    val rtspUser: String = "admin",
    val onvifUser: String = "administrator",
    val password: String = "",
    val talkbackCodec: TalkbackCodec = TalkbackCodec.PCM16,
    /** Marca/sistema da câmera (CameraBrand.id): define caminhos e portas padrão. */
    val brand: String = "yoosee",
    /** Caminho da imagem leve (SD). Vazio = descobrir pelo caminho principal. */
    val subPath: String = ""
) {
    /** Yoosee exige a senha NVR; outras marcas podem ficar sem senha (padrão de fábrica). */
    val isConfigured: Boolean
        get() = host.isNotBlank() && (password.isNotBlank() || brand != "yoosee")

    /** Imagem HD. Mantém o comportamento antigo das Yoosee salvas com /onvif2. */
    val mainStreamPath: String
        get() = if (subPath.isBlank() && rtspPath.trim().trim('/').lowercase() == "onvif2") "/onvif1" else rtspPath

    /** Imagem SD (mais leve), se a câmera tiver. */
    val subStreamPath: String?
        get() = subPath.trim().takeIf { it.isNotEmpty() }
            ?: if (rtspPath.trim().trim('/').lowercase() in setOf("onvif1", "onvif2")) "/onvif2" else null
}
