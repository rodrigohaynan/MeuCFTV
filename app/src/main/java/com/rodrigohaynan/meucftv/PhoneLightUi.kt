package com.rodrigohaynan.meucftv

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Conversa com o celular-câmera sobre a lanterna, pela rede de casa ou pela internet. */
object PhoneLightClient {
    /**
     * Envia [command] (ou só pergunta, se null). Devolve null se o outro celular está com uma
     * versão sem este recurso. Fora da thread principal.
     */
    fun send(context: Context, config: CameraConfig, command: String?): PhoneLightState? {
        val route = RemoteAccess.routeConfig(context, config)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(route.host, route.rtspPort), 3_000)
            socket.soTimeout = 6_000
            val auth = Base64.getEncoder()
                .encodeToString("${PhoneLiveServer.USER}:${config.password}".toByteArray(Charsets.UTF_8))
            val method = if (command == null) "GET_PARAMETER" else "SET_PARAMETER"
            socket.getOutputStream().write(
                (
                    "$method rtsp://${config.host}:${config.rtspPort}${PhoneLiveServer.PATH} RTSP/1.0\r\n" +
                        "CSeq: 1\r\nAuthorization: Basic $auth\r\n" +
                        (if (command != null) "${PhoneLightState.HEADER}: $command\r\n" else "") + "\r\n"
                    ).toByteArray(Charsets.UTF_8)
            )
            val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val first = reader.readLine() ?: throw IOException("sem resposta")
            if (!first.contains(" 200")) throw IOException(first)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("${PhoneLightState.HEADER}:", ignoreCase = true)) {
                    return PhoneLightState.decode(line.substringAfter(':'))
                }
            }
        }
        return null
    }
}

/** Ao vivo › Luz: lanterna do celular-câmera. */
@Composable
fun LightPanel(config: CameraConfig) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember(config.host, config.password) { mutableStateOf<PhoneLightState?>(null) }
    var message by remember(config.host) { mutableStateOf("Consultando a câmera...") }
    var busy by remember { mutableStateOf(false) }

    suspend fun talk(command: String?) {
        runCatching { withContext(Dispatchers.IO) { PhoneLightClient.send(context, config, command) } }
            .onSuccess {
                state = it
                message = when {
                    it == null -> "Atualize o MeuCFTV no celular da câmera para usar a luz."
                    !it.available -> "Sem lanterna para usar agora (lente frontal, câmera parada ou celular quente)."
                    else -> ""
                }
            }
            .onFailure { message = "O celular da câmera não respondeu. Tente de novo." }
    }

    fun command(value: String) {
        busy = true
        scope.launch {
            talk(value)
            delay(700) // a lanterna leva um instante para mudar
            talk(null)
            busy = false
        }
    }

    LaunchedEffect(config.host, config.password) {
        while (true) {
            if (!busy) talk(null)
            delay(10_000)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        val light = state
        if (light != null) {
            Button(
                enabled = !busy && light.available,
                onClick = { command(if (light.on) PhoneLightState.OFF else PhoneLightState.ON) }
            ) { Text(if (light.on) "Apagar lanterna" else "Acender lanterna") }
            Text(
                "Pelo botão, apaga sozinha em 5 minutos." + if (light.dark) " Agora está escuro lá." else "",
                style = MaterialTheme.typography.bodySmall
            )
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Acender com movimento no escuro", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Acende quando alguém passa e apaga 30 s depois do último movimento.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    enabled = !busy,
                    checked = light.motion,
                    onCheckedChange = {
                        command(if (it) PhoneLightState.MOTION_ON else PhoneLightState.MOTION_OFF)
                    }
                )
            }
        }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    }
}
