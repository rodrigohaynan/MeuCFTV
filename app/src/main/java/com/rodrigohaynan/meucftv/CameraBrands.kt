package com.rodrigohaynan.meucftv

import java.net.URI

/**
 * Marcas de câmera que o MeuCFTV sabe ligar sozinho, todas pelos padrões abertos
 * RTSP e ONVIF na rede local (sem nuvem nem código dos fabricantes).
 * {u} e {p} nos caminhos viram usuário e senha.
 */
enum class CameraBrand(
    val id: String,
    val label: String,
    val onvifPort: Int,
    val user: String,
    val onvifUser: String,
    /** Caminhos HD a testar, do mais comum ao menos comum. */
    val mainPaths: List<String>,
    /** Caminho SD correspondente a cada caminho HD (mesma posição), "" se não houver. */
    val subPaths: List<String>,
    val passwordHint: String
) {
    YOOSEE(
        "yoosee", "Yoosee", 5000, "admin", "admin",
        listOf("/onvif1"),
        listOf("/onvif2"),
        "Senha NVR, criada no app Yoosee (Configurações da câmera › Senha NVR)."
    ),
    ICSEE(
        "icsee", "iCSee / XMEye", 8899, "admin", "admin",
        listOf(
            "/user={u}&password={p}&channel=1&stream=0.sdp?",
            "/user={u}&password={p}&channel=1&stream=0.sdp?real_stream",
            "/user={u}_password={p}_channel=0_stream=0.sdp?real_stream",
            "/user={u}_password={p}_channel=1_stream=0.sdp"
        ),
        listOf(
            "/user={u}&password={p}&channel=1&stream=1.sdp?",
            "/user={u}&password={p}&channel=1&stream=1.sdp?real_stream",
            "/user={u}_password={p}_channel=0_stream=1.sdp?real_stream",
            "/user={u}_password={p}_channel=1_stream=1.sdp"
        ),
        "Senha da câmera no iCSee. Se nunca foi criada, deixe em branco."
    ),
    HIKVISION(
        "hikvision", "Hikvision / HiLook / EZVIZ", 80, "admin", "admin",
        listOf("/Streaming/Channels/101", "/h264/ch1/main/av_stream"),
        listOf("/Streaming/Channels/102", "/h264/ch1/sub/av_stream"),
        "Senha do usuário admin da câmera (na EZVIZ: o código de verificação da etiqueta)."
    ),
    DAHUA(
        "dahua", "Intelbras / Dahua / Imou", 80, "admin", "admin",
        listOf("/cam/realmonitor?channel=1&subtype=0"),
        listOf("/cam/realmonitor?channel=1&subtype=1"),
        "Senha do admin da câmera (Intelbras Mibo/Imou: a senha do dispositivo ou o código da etiqueta)."
    ),
    TAPO(
        "tapo", "TP-Link Tapo", 2020, "", "",
        listOf("/stream1"),
        listOf("/stream2"),
        "Usuário e senha da \"Conta da câmera\" criada no app Tapo (Configurações avançadas)."
    ),
    GENERIC(
        "onvif", "Outra marca (ONVIF)", 80, "admin", "admin",
        listOf("/", "/live", "/stream1", "/11", "/ch0_0.h264", "/0"),
        listOf("", "", "/stream2", "/12", "/ch0_1.h264", "/1"),
        "Usuário e senha de acesso da câmera (muitas usam admin)."
    );

    companion object {
        fun byId(id: String): CameraBrand = entries.firstOrNull { it.id == id } ?: YOOSEE

        /** Palpite da marca pelo que a busca na rede encontrou. */
        fun guess(found: DiscoveredCamera): CameraBrand {
            val text = (found.name + " " + found.hardware).lowercase()
            return when {
                found.onvifPort == 5000 -> YOOSEE
                found.onvifPort == 8899 || text.contains("nvt") || text.contains("xm") -> ICSEE
                found.onvifPort == 2020 || text.contains("tapo") || text.contains("tp-link") -> TAPO
                text.contains("hik") || text.contains("ds-2") || text.contains("ezviz") -> HIKVISION
                text.contains("dahua") || text.contains("intelbras") || text.contains("imou") ||
                    text.contains("ipc-h") || text.contains("vip ") -> DAHUA
                else -> GENERIC
            }
        }
    }
}

fun CameraBrand.fill(template: String, user: String, password: String): String =
    template.replace("{u}", user).replace("{p}", password)

/** Configuração inicial de uma marca, antes da descoberta automática. */
fun CameraBrand.defaults(name: String, host: String, onvifPort: Int? = null): CameraConfig =
    CameraConfig(
        name = name,
        host = host,
        rtspPort = 554,
        onvifPort = onvifPort ?: this.onvifPort,
        rtspPath = fill(mainPaths.first(), user, ""),
        rtspUser = user,
        onvifUser = onvifUser,
        password = "",
        brand = id,
        subPath = fill(subPaths.first(), user, "")
    )

/**
 * Liga a câmera "sozinho": primeiro pergunta à câmera pelo ONVIF qual é o endereço
 * do vídeo; se não der, testa os caminhos conhecidos da marca (e depois das outras).
 */
object CameraAutoSetup {
    data class Result(val config: CameraConfig?, val message: String)

    fun run(base: CameraConfig, onProgress: (String) -> Unit = {}): Result {
        val brand = CameraBrand.byId(base.brand)
        var sawAuthError = false
        var sawRtsp = false

        // 1) ONVIF: a câmera informa o caminho exato (HD e SD).
        val onvifPorts = listOf(base.onvifPort, brand.onvifPort, 80, 8899, 5000, 2020, 8000, 8080).distinct()
        for (port in onvifPorts) {
            onProgress("Perguntando à câmera pelo ONVIF (porta $port)...")
            val uris = runCatching {
                OnvifClient(base.copy(onvifPort = port, onvifUser = base.onvifUser.ifBlank { base.rtspUser }))
                    .streamUris()
            }.getOrDefault(emptyList())
            val main = uris.firstOrNull() ?: continue
            val parsed = parseRtsp(main) ?: continue
            val sub = uris.getOrNull(1)?.let { parseRtsp(it) }
            val candidate = base.copy(
                onvifPort = port,
                rtspPort = parsed.second,
                rtspPath = parsed.first,
                subPath = sub?.first.orEmpty()
            )
            when (val code = describe(candidate)) {
                in 200..299 -> return Result(candidate, "Conectado pelo ONVIF.")
                401 -> sawAuthError = true
                else -> if (code > 0) sawRtsp = true
            }
        }

        // 2) Caminhos conhecidos: primeiro os da marca escolhida, depois os das outras.
        val brands = listOf(brand) + CameraBrand.entries.filter { it != brand }
        for (b in brands) {
            for ((index, template) in b.mainPaths.withIndex()) {
                val candidate = base.copy(
                    rtspPath = b.fill(template, base.rtspUser, base.password),
                    subPath = b.fill(b.subPaths.getOrElse(index) { "" }, base.rtspUser, base.password),
                    brand = if (b == brand) base.brand else b.id
                )
                onProgress("Testando ${b.label}...")
                when (val code = describe(candidate)) {
                    in 200..299 -> return Result(candidate, "Conectado (${b.label}).")
                    401 -> sawAuthError = true
                    -1 -> return Result(
                        null,
                        "A câmera não responde na porta RTSP ${base.rtspPort}. Confira o IP e se " +
                            "este celular está no mesmo Wi‑Fi da câmera."
                    )
                    else -> sawRtsp = true
                }
            }
        }

        return Result(
            null,
            when {
                sawAuthError -> "A câmera recusou o usuário ou a senha. Confira a senha no app da câmera."
                sawRtsp -> "A câmera responde, mas não achei o caminho do vídeo. Use Ajustar manualmente."
                else -> "Não consegui falar com a câmera."
            }
        )
    }

    /** -1 = sem conexão; senão o código RTSP. */
    private fun describe(config: CameraConfig): Int =
        try {
            RtspSdpProbe.describeCode(config)
        } catch (_: java.net.ConnectException) {
            -1
        } catch (_: java.net.SocketTimeoutException) {
            -1
        } catch (_: java.net.NoRouteToHostException) {
            -1
        } catch (_: Exception) {
            0
        }

    /** "rtsp://ip:554/caminho?x" -> ("/caminho?x", 554). Credenciais na URL são descartadas. */
    private fun parseRtsp(uri: String): Pair<String, Int>? =
        runCatching {
            val parsed = URI(uri.replace(" ", "%20"))
            val path = (parsed.rawPath ?: "/").ifBlank { "/" } +
                (parsed.rawQuery?.let { "?$it" } ?: "")
            path to (if (parsed.port > 0) parsed.port else 554)
        }.getOrNull()
}
