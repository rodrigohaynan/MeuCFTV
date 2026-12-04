package com.rodrigohaynan.meucftv

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

/**
 * Pergunta ao celular Hub (pelo servidor ao vivo dele, porta 8556) como está a
 * gravação na nuvem. Assim o celular que só assiste mostra por que não há clipes.
 */
object HubStatusProbe {
    const val HEADER = "X-MeuCFTV-Dvr"

    sealed class Result {
        /** Hub respondeu: linhas da situação dele. */
        class Ok(val lines: List<String>) : Result()

        /** Hub com versão antiga (sem este recurso). */
        object OldVersion : Result()

        object WrongPassword : Result()

        class Unreachable(val reason: String) : Result()
    }

    fun encode(text: String): String =
        text.lines()
            .map { it.replace("|", "/").trim() }
            .filter { it.isNotBlank() }
            .joinToString(" | ")
            .take(900)

    fun decode(value: String): List<String> =
        value.split(" | ").map { it.trim() }.filter { it.isNotBlank() }

    fun fetch(host: String, password: String, port: Int = PhoneLiveServer.PORT): Result =
        try {
            // Fora de casa, pergunta pelo acesso remoto.
            val (routeHost, routePort) = RemoteAccess.routeAny(host, port)
            Socket().use { socket ->
                socket.connect(InetSocketAddress(routeHost, routePort), 2_500)
                socket.soTimeout = 4_000
                val auth = Base64.getEncoder()
                    .encodeToString("${PhoneLiveServer.USER}:$password".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().write(
                    (
                        "OPTIONS rtsp://$host:$port${PhoneLiveServer.PATH} RTSP/1.0\r\n" +
                            "CSeq: 1\r\n" +
                            "Authorization: Basic $auth\r\n\r\n"
                        ).toByteArray(Charsets.UTF_8)
                )
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                val lines = ArrayList<String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    lines += line
                }
                val statusLine = lines.firstOrNull().orEmpty()
                when {
                    statusLine.contains(" 401") -> Result.WrongPassword
                    !statusLine.contains(" 200") -> Result.Unreachable(statusLine.ifBlank { "sem resposta" })
                    else -> {
                        val header = lines.firstOrNull { it.startsWith("$HEADER:", ignoreCase = true) }
                        if (header == null) {
                            Result.OldVersion
                        } else {
                            Result.Ok(decode(header.substringAfter(':')))
                        }
                    }
                }
            }
        } catch (error: IOException) {
            Result.Unreachable(error.message ?: error.javaClass.simpleName)
        }

    /** Explica em linguagem simples o que falta no Hub para gravar. */
    fun advice(
        lines: List<String>,
        viewerEmail: String,
        viewerCameras: List<SavedCamera>
    ): List<String> {
        val text = lines.joinToString("\n")
        val tips = ArrayList<String>()

        if (text.contains("conecte a nuvem") || text.contains("sem gravar: nuvem")) {
            tips += "O celular Hub NÃO está conectado à nuvem, então nada é gravado. " +
                "Nele: Configurações > Nuvem do DVR > Entrar com Google " +
                "(use a mesma conta deste celular)."
        }
        if (text.contains("DVR na nuvem desligado")) {
            tips += "No celular Hub, ligue \"DVR na nuvem\" em Configurações > Nuvem do DVR."
        }

        val hubEmail = lines.firstOrNull { it.startsWith("Nuvem: Google Drive") }
            ?.substringAfter("Google Drive")?.trim().orEmpty()
        if (hubEmail.isNotBlank() && viewerEmail.isNotBlank() &&
            !hubEmail.equals(viewerEmail, ignoreCase = true)
        ) {
            tips += "O Hub grava na conta $hubEmail, mas este celular está vendo a conta " +
                "$viewerEmail. Entre com a mesma conta Google nos dois."
        }

        val marked = lines.firstOrNull { it.startsWith("Marcadas para gravar:") }
            ?.substringAfter(':')?.trim().orEmpty()
        if (marked.isNotBlank()) {
            viewerCameras
                .filter { it.config.isConfigured && it.config.rtspPath != PhoneLiveServer.PATH }
                .filter { camera -> marked.split(", ").none { it.equals(camera.config.name, ignoreCase = true) } }
                .forEach { camera ->
                    tips += "\"${camera.config.name}\" não aparece entre as câmeras que o celular Hub grava " +
                        "(lá: $marked). Nele: Configurações > Câmeras > cadastre a câmera e toque em Gravar."
                }
        }

        val mic = lines.firstOrNull { it.startsWith("Microfone:") }?.substringAfter(':')?.trim().orEmpty()
        when {
            mic.startsWith("desligado") -> tips += "Sem som do celular Hub: nele, em Configurações > " +
                "Câmera deste celular, ligue \"Gravar o som do microfone\" e toque em Salvar."
            mic.startsWith("sem permissão") -> tips += "Sem som do celular Hub: permita o microfone para o " +
                "MeuCFTV nas configurações do Android dele."
            mic.isNotBlank() && mic != "ligado" -> tips += "Microfone do celular Hub: $mic"
        }
        val version = lines.firstOrNull { it.startsWith("Versão do app:") }?.substringAfter(':')?.trim().orEmpty()
        if (version.isNotBlank() && BuildConfigVersion.name.isNotBlank() && version != BuildConfigVersion.name) {
            tips += "O celular Hub está com a versão $version e este com ${BuildConfigVersion.name}. " +
                "Instale a mesma versão nos dois."
        }

        if (text.contains("abra o MeuCFTV neste celular")) {
            tips += "Abra o app MeuCFTV no celular Hub uma vez para liberar a câmera dele."
        }
        if (text.contains("falha no envio")) {
            tips += "O Hub grava, mas não consegue enviar para a nuvem. " +
                "Confira a internet dele e o login Google."
        }
        return tips
    }
}

/** Versão deste app (preenchida ao abrir o app). */
object BuildConfigVersion {
    @Volatile var name: String = ""
}
