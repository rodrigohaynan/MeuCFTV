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
    val subPath: String = "",
    /** Acesso pela internet com porta aberta no roteador: nome DDNS (opcional). */
    val publicHost: String = "",
    /** Porta externa no roteador que leva à porta RTSP da câmera (0 = não usa). */
    val publicRtspPort: Int = 0,
    /** Porta externa para o ONVIF/PTZ (0 = não usa). */
    val publicOnvifPort: Int = 0,
    /** IP de internet da rede da câmera, aprendido sozinho quando um celular está nela. */
    val publicIp: String = "",
    val publicIpAt: Long = 0L,
    /** Identidade ONVIF da câmera: serve para achá-la de novo se o roteador trocar o IP. */
    val deviceId: String = ""
) {
    /** Endereço de internet a tentar fora da rede da câmera (DDNS tem prioridade). */
    val publicTarget: String?
        get() = if (publicRtspPort <= 0) null else publicHost.trim().ifBlank { publicIp.trim() }.ifBlank { null }

    /** Yoosee exige a senha NVR; outras marcas podem ficar sem senha (padrão de fábrica). */
    val isConfigured: Boolean
        get() = host.isNotBlank() && (password.isNotBlank() || brand != "yoosee")

    /** Imagem HD. Mantém o comportamento antigo das Yoosee salvas com /onvif2. */
    val mainStreamPath: String
        get() = if (subPath.isBlank() && rtspPath.trim().trim('/').lowercase() == "onvif2") "/onvif1" else rtspPath

    /** O SD das Yoosee (/onvif2) vem sem som; o áudio só existe na imagem principal. */
    val subStreamIsSilent: Boolean
        get() = subStreamPath?.trim('/')?.lowercase() == "onvif2"

    /** Imagem SD (mais leve), se a câmera tiver. */
    val subStreamPath: String?
        get() = subPath.trim().takeIf { it.isNotEmpty() }
            ?: if (rtspPath.trim().trim('/').lowercase() in setOf("onvif1", "onvif2")) "/onvif2" else null
}
